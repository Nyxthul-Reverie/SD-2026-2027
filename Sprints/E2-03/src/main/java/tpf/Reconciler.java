package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

final class Reconciler implements AutoCloseable {
    private record Desafio(String chunk, int inicio, int comprimento, String nonce, String esperado) {
        String linha() {
            return chunk + ";" + inicio + ";" + comprimento + ";" + nonce + ";" + esperado;
        }
    }

    private record Alvo(Desafio desafio, List<String> replicas) {
    }

    private final EscritaReplicada escrita;
    private final Recovery recovery;
    private final ScheduledExecutorService temporizador = Executors.newSingleThreadScheduledExecutor(tarefa -> {
        Thread thread = new Thread(tarefa, "reconciliacao");
        thread.setDaemon(true);
        return thread;
    });
    private final SecureRandom aleatorio = new SecureRandom();
    private final Path ficheiroDesafios;
    private final Path ficheiroUsados;
    private final Path ficheiroVersao;
    private final List<Desafio> desafios = new ArrayList<>();
    private final Set<String> usados = new HashSet<>();
    private final Set<String> preparados = new HashSet<>();
    private volatile long versao;
    private long publicacaoEm;
    private byte[] ultimoCatalogo;

    Reconciler(EscritaReplicada escrita, Recovery recovery) throws IOException {
        this.escrita = escrita;
        this.recovery = recovery;
        ficheiroDesafios = escrita.pasta.resolve("desafios.txt");
        ficheiroUsados = escrita.pasta.resolve("desafios-usados.txt");
        ficheiroVersao = escrita.pasta.resolve("versao-manifesto.txt");
        if (Files.isRegularFile(ficheiroVersao)) {
            versao = Long.parseLong(Files.readString(ficheiroVersao).strip());
        }
        if (Files.isRegularFile(ficheiroDesafios)) {
            for (String linha : Files.readAllLines(ficheiroDesafios)) {
                String[] c = linha.split(";", -1);
                desafios.add(new Desafio(c[0], Integer.parseInt(c[1]), Integer.parseInt(c[2]), c[3], c[4]));
                preparados.add(c[0]);
            }
        }
        if (Files.isRegularFile(ficheiroUsados)) {
            usados.addAll(Files.readAllLines(ficheiroUsados));
        }
    }

    long versao() {
        return versao;
    }

    void iniciar() {
        temporizador.scheduleWithFixedDelay(this::ronda, 0, Wire.RECONCILIACAO_MS, TimeUnit.MILLISECONDS);
    }

    private void ronda() {
        try {
            repararSubreplicados();
            escrita.naFila(() -> {
                removerExcesso();
                desafiarPosse();
                publicarManifesto();
                return null;
            }).join();
        } catch (IOException | RuntimeException e) {
            if (!temporizador.isShutdown()) {
                escrita.evento("ERRO;RECONCILIACAO;" + e.getMessage());
            }
        }
    }

    private void repararSubreplicados() throws IOException {
        List<EntradaCatalogo> fila = escrita.naFila(() -> {
            var faltam = new ArrayList<EntradaCatalogo>();
            for (EntradaCatalogo e : escrita.catalogo().entradas()) {
                int copias = escrita.rede.copiasAtivas(e);
                if (copias < Wire.r() && !escrita.emCurso(e.chunkId())) {
                    escrita.evento("SUBREPLICADO;" + e.chunkId() + ";" + copias + "/" + Wire.r());
                    faltam.add(e);
                }
            }
            return faltam.stream().sorted(Comparator.comparingInt(escrita.rede::copiasAtivas))
                    .limit(Wire.REPARACOES_POR_RONDA).toList();
        }).join();

        for (EntradaCatalogo e : fila) {
            Sealed bytes = local(e.chunkId());
            String origem = "lider";
            if (bytes == null) {
                var carga = recovery.pedirChunk(e, true, new ArrayList<>());
                if (carga == null) {
                    continue;
                }
                bytes = carga.sealed();
                origem = carga.replica();
            }
            Sealed dados = bytes;
            String fonte = origem;
            escrita.naFila(() -> {
                prepararDesafios(e.chunkId(), dados.cifrado());
                return escrita.reparar(e, dados, fonte);
            }).join();
        }
    }

    private Sealed local(String id) {
        try {
            byte[] dados = Files.readAllBytes(escrita.selados.resolve(id + ".bin"));
            if (Wire.hash(dados).equals(id)) {
                return Sealed.ler(id, Files.readString(escrita.selados.resolve(id + ".hdr")), dados);
            }
        } catch (IOException | IllegalArgumentException e) {
            // O FETCH trata os casos em que os ficheiros locais não estão disponíveis.
        }
        return null;
    }

    private void removerExcesso() throws IOException {
        for (EntradaCatalogo e : escrita.catalogo().entradas()) {
            var destinos = escrita.rede.estados().stream()
                    .filter(r -> r.estado() != HeartbeatMonitor.Estado.MORTA && e.replicas().contains(r.id()))
                    .sorted(Comparator.comparingLong((ReplicaRegistry.EstadoReplica r) -> r.quota() - r.usados())
                            .thenComparing(ReplicaRegistry.EstadoReplica::id))
                    .toList();
            int excesso = destinos.size() - Wire.r();
            if (excesso <= 0) {
                continue;
            }
            escrita.evento("EXCESSO;" + e.chunkId() + ";" + excesso);
            for (var replica : destinos) {
                if (escrita.rede.enviar(replica.id(), Wire.Tipo.DELETE.encode(e.chunkId()))) {
                    escrita.catalogo().retirar(e.chunkId(), replica.id());
                    escrita.evento("REMOVIDO;" + e.chunkId() + ";" + replica.id());
                    if (--excesso == 0) {
                        break;
                    }
                }
            }
        }
    }

    void prepararDesafios(String chunk, byte[] bytes) throws IOException {
        if (preparados.contains(chunk) || bytes.length < Wire.DESAFIO_BYTES) {
            return;
        }
        var novos = new ArrayList<>(desafios);
        for (int i = 0; i < Wire.DESAFIOS_POR_CHUNK; i++) {
            int inicio = aleatorio.nextInt(bytes.length - Wire.DESAFIO_BYTES + 1);
            byte[] nonce = new byte[32];
            aleatorio.nextBytes(nonce);
            byte[] excerto = Arrays.copyOfRange(bytes, inicio, inicio + Wire.DESAFIO_BYTES);
            novos.add(new Desafio(chunk, inicio, Wire.DESAFIO_BYTES, Wire.base64(nonce),
                    Wire.hashPosse(nonce, excerto)));
        }
        gravarLinhas(ficheiroDesafios, novos.stream().map(Desafio::linha).toList());
        desafios.addAll(novos.subList(desafios.size(), novos.size()));
        preparados.add(chunk);
    }

    private void desafiarPosse() throws IOException {
        // Os chunks herdados do E2-03 também ganham desafios se existirem localmente.
        for (EntradaCatalogo e : escrita.catalogo().entradas()) {
            if (!preparados.contains(e.chunkId())) {
                Sealed s = local(e.chunkId());
                if (s != null) {
                    prepararDesafios(e.chunkId(), s.cifrado());
                }
            }
        }
        var alvos = new ArrayList<Alvo>();
        for (Desafio d : desafios) {
            if (!usados.contains(d.nonce())) {
                List<String> replicas = escrita.rede.ordenar(escrita.catalogo().copias(d.chunk()), true);
                if (!replicas.isEmpty()) {
                    alvos.add(new Alvo(d, replicas));
                }
            }
        }
        if (alvos.isEmpty()) {
            return;
        }
        Alvo alvo = alvos.get(aleatorio.nextInt(alvos.size()));
        Desafio d = alvo.desafio();
        String replica = alvo.replicas().get(aleatorio.nextInt(alvo.replicas().size()));
        var consumidos = new HashSet<>(usados);
        consumidos.add(d.nonce());
        gravarLinhas(ficheiroUsados, consumidos.stream().sorted().toList());
        usados.add(d.nonce());

        escrita.rede.pedir(replica, "POSSE", d.chunk(), Integer.toString(d.inicio()),
                Integer.toString(d.comprimento()), d.nonce()).thenAccept(c -> {
            try {
                if (c == null || c.length != 4 || !d.esperado().equals(c[3])) {
                    escrita.rede.invalida(d.chunk(), replica, "POSSE_FALHOU");
                } else {
                    escrita.evento("POSSE_OK;" + d.chunk() + ";" + replica);
                }
            } catch (IOException e) {
                escrita.evento("ERRO;POSSE;" + d.chunk() + ";" + replica);
            }
        });
    }

    private static void gravarLinhas(Path destino, List<String> linhas) throws IOException {
        ArquivosAtomicos.publicar(destino, (String.join("\n", linhas) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private void publicarManifesto() throws IOException, java.security.GeneralSecurityException {
        var vivas = escrita.rede.estados().stream()
                .filter(r -> r.estado() == HeartbeatMonitor.Estado.VIVA).toList();
        if (vivas.isEmpty()) {
            return;
        }
        long agora = System.nanoTime();
        byte[] catalogo = escrita.catalogo().paraManifesto();
        boolean atrasada = vivas.stream().anyMatch(r -> escrita.rede.versaoReplica(r.id()) < versao);
        if (!atrasada && Arrays.equals(catalogo, ultimoCatalogo)
                && agora - publicacaoEm < TimeUnit.MILLISECONDS.toNanos(Wire.MANIFESTO_MS)) {
            return;
        }

        long novaVersao = Math.incrementExact(versao);
        Sealed s = recovery.crypto().seal(Recovery.serializarManifesto(novaVersao, catalogo));
        String mensagem = Wire.Tipo.MANIFESTO.encode(Long.toString(novaVersao), s.id(),
                Integer.toString(s.keyVersion()), Wire.base64(s.salt()), Wire.base64(s.nonce()),
                Wire.base64(s.cifrado()));
        ArquivosAtomicos.publicar(ficheiroVersao, Long.toString(novaVersao).getBytes(StandardCharsets.UTF_8));
        versao = novaVersao;
        vivas.forEach(r -> escrita.rede.enviar(r.id(), mensagem));
        ultimoCatalogo = catalogo;
        publicacaoEm = agora;
        escrita.evento("MANIFESTO;" + novaVersao);
    }

    @Override
    public void close() {
        temporizador.shutdownNow();
    }
}
