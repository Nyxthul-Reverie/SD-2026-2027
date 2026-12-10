package tpf;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

final class EscritaReplicada implements AutoCloseable {
    private static final class Escrita {
        final String chunkId;
        final long tamanho;
        final String store;
        final String origem;
        final Set<String> tentadas = new HashSet<>();
        final Set<String> pendentes = new HashSet<>();
        int ronda;
        ScheduledFuture<?> timeout;

        Escrita(ArquivoLocal.ChunkSelado chunk, String store, String origem) {
            chunkId = chunk.id();
            tamanho = chunk.tamanho();
            this.store = store;
            this.origem = origem;
        }
    }

    private final ScheduledExecutorService fila = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, Escrita> escritas = new HashMap<>();
    private final Catalog catalogo;
    private final ReplicaRegistry registry;
    private final PubSubHub hub;
    final Path pasta;
    final Path selados;
    final RedeArquivo rede;
    final boolean precisaRecuperar;
    private Reconciler reconciler;
    private final Path eventos;

    EscritaReplicada(Path pasta, InetSocketAddress endereco) throws IOException, GeneralSecurityException {
        this.pasta = pasta;
        precisaRecuperar = Files.exists(pasta.resolve("master.key"))
                && Files.notExists(pasta.resolve("catalogo.txt"));
        selados = pasta.resolve("selados");
        eventos = pasta.resolve("eventos-lider.txt");
        catalogo = new Catalog(pasta);
        registry = new ReplicaRegistry(this::evento);
        hub = new PubSubHub(endereco, pasta, pub -> fila.execute(() -> receber(pub)), this::evento);
        rede = new RedeArquivo(hub, registry, catalogo, fila, this::evento, precisaRecuperar);
        hub.idsRegistados().forEach(registry::conhecer);
    }

    void iniciar() throws IOException, InterruptedException {
        hub.iniciar();
        long intervalo = Math.max(1, Math.min(Wire.PERIODO_HB_MS, Wire.SUSPEITA_MS) / 4);
        fila.scheduleWithFixedDelay(() -> registry.atualizarEstados(agora()), intervalo,
                intervalo, TimeUnit.MILLISECONDS);
    }

    void iniciarManutencao(Recovery recovery) throws IOException {
        reconciler = new Reconciler(this, recovery);
        reconciler.iniciar();
    }

    Catalog catalogo() {
        return catalogo;
    }

    <T> CompletableFuture<T> naFila(java.util.concurrent.Callable<T> trabalho) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return trabalho.call();
            } catch (Exception e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }, fila);
    }

    CompletableFuture<Integer> configurar(int r) {
        return naFila(() -> {
            int anterior = Wire.r();
            Wire.configurarR(r);
            try {
                catalogo.substituirTudo(catalogo.entradas());
            } catch (IOException e) {
                Wire.configurarR(anterior);
                throw e;
            }
            evento("CONFIG;" + r);
            return r;
        });
    }

    boolean emCurso(String chunk) {
        return escritas.containsKey(chunk);
    }

    private boolean iniciarStore(EntradaCatalogo entrada, byte[] hdr, byte[] bin, String origem) {
        if (emCurso(entrada.chunkId()) || !Wire.hash(bin).equals(entrada.chunkId())
                || bin.length != entrada.tamanho()) {
            return false;
        }
        var meta = new ArquivoLocal.ChunkSelado(entrada.chunkId(), entrada.lsnDe(),
                entrada.lsnAte(), entrada.tamanho());
        var escrita = new Escrita(meta, "STORE;" + entrada.chunkId() + ";" + Wire.base64(hdr)
                + ";" + Wire.base64(bin), origem);
        escritas.put(entrada.chunkId(), escrita);
        ronda(escrita);
        return true;
    }

    boolean reparar(EntradaCatalogo e, Sealed dados, String origem) {
        EntradaCatalogo atual = catalogo.entrada(e.chunkId());
        return atual != null && rede.copiasAtivas(atual) < Wire.r()
                && iniciarStore(atual, dados.cabecalho().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                dados.cifrado(), origem);
    }

    int porto() {
        return hub.getPort();
    }

    String gerarToken() {
        return hub.gerarToken();
    }

    CompletableFuture<Boolean> remover(String id) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                if (!hub.remover(id)) {
                    return false;
                }
                escritas.values().forEach(e -> e.pendentes.remove(id));
                registry.remover(id);
                return true;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }, fila);
    }

    CompletableFuture<List<String>> estado() {
        return CompletableFuture.supplyAsync(() -> {
            hub.idsRegistados().forEach(registry::conhecer);
            List<EntradaCatalogo> entradas = catalogo.entradas();
            long duraveis = entradas.stream().filter(e -> e.estado() == EntradaCatalogo.Estado.DURAVEL).count();
            long subreplicados = entradas.stream().filter(e -> rede.copiasAtivas(e) < Wire.r()).count();
            long excesso = entradas.stream().filter(e -> rede.copiasAtivas(e) > Wire.r()).count();
            Map<String, Integer> porReplica = new HashMap<>();
            entradas.forEach(e -> e.replicas().forEach(id -> porReplica.merge(id, 1, Integer::sum)));
            var linhas = new ArrayList<String>();
            linhas.add("SELADO " + (entradas.size() - duraveis) + " · DURAVEL " + duraveis
                    + " · SUBREPLICADO " + entradas.stream().filter(EntradaCatalogo::subreplicado).count());
            linhas.add("R=" + Wire.r() + " · <R " + subreplicados + " · =R "
                    + (entradas.size() - subreplicados - excesso) + " · >R " + excesso
                    + " · manifesto v" + (reconciler == null ? 0 : reconciler.versao())
                    + " · reparações " + escritas.values().stream().filter(e -> e.origem != null).count());
            for (var r : registry.estados()) {
                linhas.add(r.id() + " · " + r.estado() + " · " + r.usados() + "/" + r.quota()
                        + " bytes · " + porReplica.getOrDefault(r.id(), 0) + " chunks");
            }
            return linhas;
        }, fila);
    }

    // O callback da selagem só enfileira trabalho. Disco e rede da replicação
    // não retêm o monitor de ArquivoLocal durante a ronda ou a espera pelo ACK.
    void selado(ArquivoLocal.ChunkSelado chunk) {
        fila.execute(() -> iniciarEscrita(chunk, 1));
    }

    private void iniciarEscrita(ArquivoLocal.ChunkSelado chunk, int tentativa) {
        try {
            if (catalogo.contem(chunk.id())) {
                catalogo.adicionar(chunk.id(), chunk.lsnDe(), chunk.lsnAte(), chunk.tamanho());
                return;
            }
            byte[] hdr = Files.readAllBytes(selados.resolve(chunk.id() + ".hdr"));
            byte[] bin = Files.readAllBytes(selados.resolve(chunk.id() + ".bin"));
            if (bin.length != chunk.tamanho() || !Wire.hash(bin).equals(chunk.id())) {
                throw new IOException("Chunk local alterado.");
            }
            catalogo.adicionar(chunk.id(), chunk.lsnDe(), chunk.lsnAte(), chunk.tamanho());
            if (reconciler != null) {
                reconciler.prepararDesafios(chunk.id(), bin);
            }
            iniciarStore(catalogo.entrada(chunk.id()), hdr, bin, null);
        } catch (IOException e) {
            evento("ERRO replicação " + chunk.id() + " " + e.getMessage());
            if (tentativa < Wire.MAX_RONDAS) {
                fila.schedule(() -> iniciarEscrita(chunk, tentativa + 1), Wire.ACK_TIMEOUT_MS,
                        TimeUnit.MILLISECONDS);
            }
        }
    }

    private void ronda(Escrita escrita) {
        EntradaCatalogo entrada = catalogo.entrada(escrita.chunkId);
        int copias = rede.copiasAtivas(entrada);
        int objetivo = Wire.r() - copias;
        if (objetivo <= 0) {
            escritas.remove(escrita.chunkId);
            return;
        }
        escrita.tentadas.addAll(entrada.replicas());
        escrita.ronda++;
        evento("RONDA " + escrita.chunkId + " " + escrita.ronda);
        List<String> escolhidas = registry.reserveAndChoose(escrita.chunkId, escrita.tamanho,
                objetivo, escrita.tentadas);
        int envios = 0;
        for (String id : escolhidas) {
            escrita.tentadas.add(id);
            if (hub.publish(Wire.topicoReplica(id), escrita.store) > 0) {
                escrita.pendentes.add(id);
                envios++;
                evento("STORE " + escrita.chunkId + " -> " + id);
                if (escrita.origem != null) {
                    evento("REPARACAO;" + escrita.chunkId + ";" + escrita.origem + ";" + id);
                }
            } else {
                registry.libertar(id, escrita.tamanho);
            }
        }
        if (envios < objetivo) {
            subreplicado(escrita, copias);
        }
        escrita.timeout = fila.schedule(() -> expirar(escrita), Wire.ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private void expirar(Escrita escrita) {
        escrita.pendentes.forEach(id -> registry.libertar(id, escrita.tamanho));
        escrita.pendentes.clear();
        int copias = rede.copiasAtivas(catalogo.entrada(escrita.chunkId));
        if (escrita.ronda < Wire.MAX_RONDAS) {
            ronda(escrita);
        } else {
            subreplicado(escrita, copias);
            escritas.remove(escrita.chunkId);
        }
    }

    private void receber(PubSubHub.Publicacao pub) {
        if (!hub.ativa(pub)) {
            return;
        }
        String id = pub.id();
        String[] campos = pub.mensagem().split(";", -1);
        try {
            switch (campos[0]) {
                case "HB", "INVENTARIO", "DATA", "MANIFESTO", "POSSE" ->
                        rede.receber(id, campos, pub.mensagem(), pub.recebidaEm());
                case "ACK" -> confirmar(id, campos);
                default -> evento("ERRO mensagem desconhecida de " + id);
            }
        } catch (IOException | IllegalArgumentException e) {
            evento("ERRO mensagem inválida de " + id + " " + e.getMessage());
        }
    }

    private void confirmar(String id, String[] campos) {
        String chunkId = campos.length >= 3 && Wire.chunkIdValido(campos[2]) ? campos[2] : "-";
        if (campos.length != 4 || chunkId.equals("-")) {
            rejeitar(chunkId, id, "formato");
            return;
        }
        if (!campos[1].equals(id)) {
            rejeitar(chunkId, id, "identidade");
            return;
        }
        if (!campos[3].equals(chunkId)) {
            rejeitar(chunkId, id, "hash");
            return;
        }
        Escrita escrita = escritas.get(chunkId);
        if (escrita == null || !escrita.pendentes.contains(id)) {
            rejeitar(chunkId, id, "STORE sem confirmação pendente");
            return;
        }
        try {
            int anterior = catalogo.copias(chunkId).size();
            EntradaCatalogo entrada = catalogo.confirmar(chunkId, id);
            escrita.pendentes.remove(id);
            registry.confirmarReserva(id, escrita.tamanho);
            evento("ACK " + chunkId + " " + id);
            if (anterior < Wire.acksNecessarios() && entrada.estado() == EntradaCatalogo.Estado.DURAVEL) {
                evento("DURAVEL " + chunkId);
            }
            if (rede.copiasAtivas(entrada) < Wire.r()) {
                subreplicado(escrita, rede.copiasAtivas(entrada));
            } else {
                escrita.timeout.cancel(false);
                escrita.pendentes.forEach(pendente -> registry.libertar(pendente, escrita.tamanho));
                escritas.remove(chunkId);
            }
        } catch (IOException e) {
            rejeitar(chunkId, id, "falha ao gravar catálogo");
        }
    }

    private void rejeitar(String chunkId, String id, String motivo) {
        evento("ACK-REJEITADO " + chunkId + " " + id + " " + motivo);
    }

    private void subreplicado(Escrita escrita, int copias) {
        evento("SUBREPLICADO " + escrita.chunkId + " " + copias + "/" + Wire.r());
    }

    private static long agora() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    void evento(String mensagem) {
        try {
            ArquivosAtomicos.evento(eventos, mensagem);
        } catch (IOException e) {
            System.err.println("ERRO a gravar eventos do líder: " + mensagem);
        }
    }

    @Override
    public void close() {
        if (reconciler != null) {
            reconciler.close();
        }
        try {
            naFila(() -> {
                rede.fecharPedidos();
                return null;
            }).get(1, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException
                 | java.util.concurrent.RejectedExecutionException e) {
            evento("ERRO;ENCERRAMENTO;PEDIDOS");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            hub.stop(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            fila.shutdownNow();
        }
    }
}
