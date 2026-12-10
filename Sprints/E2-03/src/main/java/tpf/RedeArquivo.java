package tpf;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class RedeArquivo {
    record ManifestoRecebido(String replica, String texto) {
    }

    private record Pedido(String tipo, String replica, String chunk, CompletableFuture<String[]> resposta) {
    }

    private final PubSubHub hub;
    private final ReplicaRegistry registry;
    private final Catalog catalogo;
    private final ScheduledExecutorService fila;
    private final Consumer<String> evento;
    private final Map<String, Pedido> pedidos = new HashMap<>();
    private final Map<String, Long> versoes = new HashMap<>();
    private final Set<String> vistas = new HashSet<>();
    private final Map<String, Set<String>> inventarios = new HashMap<>();
    private final List<ManifestoRecebido> manifestos = new ArrayList<>();
    private boolean emRecuperacao;
    private boolean recolheManifestos;
    private boolean fechada;
    private String pedidoInventario;

    RedeArquivo(PubSubHub hub, ReplicaRegistry registry, Catalog catalogo,
                ScheduledExecutorService fila, Consumer<String> evento, boolean emRecuperacao) {
        this.hub = hub;
        this.registry = registry;
        this.catalogo = catalogo;
        this.fila = fila;
        this.evento = evento;
        this.emRecuperacao = emRecuperacao;
    }

    void receber(String id, String[] c, String texto, long recebido) throws IOException {
        switch (c[0]) {
            case "HB" -> {
                if ((c.length != 5 && c.length != 4) || !id.equals(c[1])) {
                    throw new IllegalArgumentException("HB inválido.");
                }
                boolean regresso = vistas.contains(id) && !naoMorta(id);
                long versao = c.length == 5 ? Long.parseLong(c[4]) : 0;
                if (versao < 0) {
                    throw new IllegalArgumentException("Versão negativa.");
                }
                registry.onHeartbeat(id, Long.parseLong(c[2]), Long.parseLong(c[3]), recebido);
                vistas.add(id);
                versoes.put(id, versao);
                hub.medirRtt(id);
                if (regresso) {
                    evento.accept("REGRESSO;" + id);
                }
            }
            case "INVENTARIO" -> {
                if ((c.length != 5 && c.length != 3) || !id.equals(c[1])) {
                    throw new IllegalArgumentException("Inventário inválido.");
                }
                if (c.length == 5) {
                    Wire.Tipo.INVENTARIO.decode(texto);
                    if (!c[2].equals("ligacao") && !c[2].equals(pedidoInventario)) {
                        return;
                    }
                }
                String csv = c[c.length - 1];
                var ids = new LinkedHashSet<String>();
                if (!csv.isEmpty()) {
                    for (String chunk : csv.split(",", -1)) {
                        if (!Wire.chunkIdValido(chunk) || !ids.add(chunk)) {
                            throw new IllegalArgumentException("Chunk inválido no inventário.");
                        }
                    }
                }
                if (c.length == 5 && Integer.parseInt(c[3]) != ids.size()) {
                    throw new IllegalArgumentException("Contagem do inventário inválida.");
                }
                evento.accept("INVENTARIO " + id + " " + ids.size());
                inventarios.put(id, Set.copyOf(ids));
                if (!emRecuperacao) {
                    atualizarInventario(id, ids);
                }
            }
            case "MANIFESTO" -> {
                if (recolheManifestos) {
                    Wire.Tipo.MANIFESTO.decode(texto);
                    var resposta = new ManifestoRecebido(id, texto);
                    if (!manifestos.contains(resposta)) {
                        manifestos.add(resposta);
                    }
                }
            }
            case "DATA", "POSSE" -> {
                if (c.length < 3 || !id.equals(c[1])) {
                    throw new IllegalArgumentException("Identidade da resposta inválida.");
                }
                Pedido p = pedidos.get(c[2]);
                if (p != null && id.equals(p.replica()) && c[0].equals(p.tipo())) {
                    pedidos.remove(c[2]);
                    if (c[0].equals("DATA") && (c.length != 8 || !p.chunk().equals(c[3]))) {
                        p.resposta().completeExceptionally(new IllegalArgumentException("DATA inválido."));
                    } else if (c[0].equals("DATA")) {
                        p.resposta().complete(Wire.Tipo.DATA.decode(texto));
                    } else {
                        p.resposta().complete(c.length == 4 ? Wire.Tipo.POSSE.decode(texto) : c);
                    }
                }
            }
            default -> throw new IllegalArgumentException("Tipo inválido.");
        }
    }

    private void atualizarInventario(String replica, Set<String> chunks) throws IOException {
        for (EntradaCatalogo e : catalogo.entradas()) {
            if (e.replicas().contains(replica) && !chunks.contains(e.chunkId())) {
                catalogo.retirar(e.chunkId(), replica);
                evento.accept("INVENTARIO-FALTA;" + e.chunkId() + ";" + replica);
            }
        }
        for (String chunk : chunks) {
            if (catalogo.contem(chunk)) {
                catalogo.confirmar(chunk, replica);
            } else {
                enviar(replica, Wire.Tipo.DELETE.encode(chunk));
                evento.accept("DELETE;" + chunk + ";" + replica + ";desconhecido");
            }
        }
    }

    boolean invalida(String chunk, String replica, String tipo) throws IOException {
        evento.accept(tipo + ";" + chunk + ";" + replica);
        if (!emRecuperacao && catalogo.contem(chunk)) {
            catalogo.retirar(chunk, replica);
            enviar(replica, Wire.Tipo.DELETE.encode(chunk));
            return true;
        }
        return false;
    }

    List<ReplicaRegistry.EstadoReplica> estados() {
        return registry.estados();
    }

    boolean naoMorta(String id) {
        return estados().stream().anyMatch(r -> id.equals(r.id()) && conta(r));
    }

    private boolean conta(ReplicaRegistry.EstadoReplica r) {
        return r.estado() == HeartbeatMonitor.Estado.VIVA
                || (!Wire.falha(4) && r.estado() == HeartbeatMonitor.Estado.SUSPEITA);
    }

    int copiasAtivas(EntradaCatalogo e) {
        return (int) estados().stream().filter(this::conta).filter(r -> e.replicas().contains(r.id())).count();
    }

    List<String> ordenar(Set<String> ids, boolean apenasVivas) {
        return estados().stream().filter(r -> ids.contains(r.id()))
                .filter(r -> apenasVivas ? r.estado() == HeartbeatMonitor.Estado.VIVA
                        : r.estado() != HeartbeatMonitor.Estado.MORTA)
                .map(ReplicaRegistry.EstadoReplica::id)
                .sorted(Comparator.comparingLong(hub::rtt).thenComparing(Comparator.naturalOrder()))
                .toList();
    }

    long versaoReplica(String replica) {
        return versoes.getOrDefault(replica, 0L);
    }

    boolean enviar(String id, String mensagem) {
        return hub.publish(Wire.topicoReplica(id), mensagem) > 0;
    }

    CompletableFuture<String[]> pedir(String replica, String tipo, String chunk, String... extras) {
        String pedido = UUID.randomUUID().toString();
        boolean fetch = tipo.equals("DATA");
        String comando = fetch ? Wire.Tipo.FETCH.encode(pedido, chunk)
                : Wire.Tipo.PEDIR_POSSE.encode(pedido, chunk, extras[0], extras[1], extras[2]);
        var resposta = new CompletableFuture<String[]>();
        if (fechada) {
            resposta.complete(null);
            return resposta;
        }
        pedidos.put(pedido, new Pedido(tipo, replica, chunk, resposta));
        if (!enviar(replica, comando)) {
            pedidos.remove(pedido);
            if (fetch) {
                resposta.complete(null);
            } else {
                // A ligação fechou antes do envio. Não houve um desafio para avaliar.
                resposta.cancel(false);
            }
        } else {
            fila.schedule(() -> {
                if (pedidos.remove(pedido) != null) {
                    resposta.complete(null);
                }
            }, Wire.ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
        return resposta;
    }

    void fecharPedidos() {
        fechada = true;
        var pendentes = List.copyOf(pedidos.values());
        pedidos.clear();
        pendentes.forEach(p -> p.resposta().cancel(false));
    }

    void pedirManifestos() {
        recolheManifestos = true;
        hub.publish(Wire.TOPICO_CONTROLO, Wire.Tipo.PEDIR_MANIFESTO.encode(UUID.randomUUID().toString()));
    }

    List<ManifestoRecebido> fecharManifestos() {
        recolheManifestos = false;
        return List.copyOf(manifestos);
    }

    void pedirInventarios() {
        pedidoInventario = UUID.randomUUID().toString();
        hub.publish(Wire.TOPICO_CONTROLO, Wire.Tipo.PEDIR_INVENTARIO.encode(pedidoInventario));
    }

    Map<String, Set<String>> inventarios() {
        return Map.copyOf(inventarios);
    }

    void concluirRecuperacao() {
        emRecuperacao = false;
        pedirInventarios();
    }
}
