package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

public final class ArquivoCheck {
    private static final Pattern SELADO = Pattern.compile(
            "SELADO;chunkId=([0-9a-f]{64}),de=([0-9]+),ate=([0-9]+),bytes=[0-9]+");
    private record Evento(long instante, String mensagem) {
    }
    private record Replica(String id, Path pasta, Set<String> chunks, long usados, long quota,
                           long rejeicoesQuota) {
    }

    private ArquivoCheck() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 2) {
            throw new IllegalArgumentException("Uso: ArquivoCheck <pastaLider> <pastaReplica>... [falhas.txt]");
        }
        Path lider = Path.of(args[0]);
        Path falhas = args[args.length - 1].endsWith(".txt") ? Path.of(args[args.length - 1]) : null;
        int limite = args.length - (falhas == null ? 0 : 1);
        if (limite < 2) {
            throw new IllegalArgumentException("Indica pelo menos uma pasta de réplica.");
        }
        var replicas = new ArrayList<Replica>();
        for (int i = 1; i < limite; i++) {
            replicas.add(lerReplica(Path.of(args[i])));
        }
        var eventos = eventos(lider.resolve("eventos-lider.txt"));
        var registos = registos(lider.resolve("registos.log"));
        int r = eventos.stream().map(Evento::mensagem).filter(m -> m.startsWith("CONFIG;"))
                .mapToInt(m -> Integer.parseInt(m.substring("CONFIG;".length()))).reduce((a, b) -> b)
                .orElse(Wire.R);
        durabilidade(lider, registos);
        replicacao(lider, replicas, r);
        ocupacao(replicas);
        reparacoes(falhas, eventos);
        zeroKnowledge(registos, replicas);
        integridade(eventos);
    }

    private static List<String> linhas(Path p) throws IOException {
        return Files.isRegularFile(p) ? Files.readAllLines(p) : List.of();
    }

    private static List<Evento> eventos(Path p) throws IOException {
        var lista = new ArrayList<Evento>();
        for (String linha : linhas(p)) {
            int separador = linha.indexOf(';');
            if (separador >= 0) {
                lista.add(new Evento(Long.parseLong(linha.substring(0, separador)), linha.substring(separador + 1)));
            }
        }
        return lista;
    }

    private static List<Registo> registos(Path p) throws IOException {
        return linhas(p).stream().map(Registo::lerLinha).toList();
    }

    private static Replica lerReplica(Path pasta) throws IOException {
        String id = pasta.getFileName().toString().replaceFirst("^dados-", "");
        long usados = 0;
        var ids = new TreeSet<String>();
        try (var ficheiros = Files.list(pasta)) {
            for (Path bin : ficheiros.filter(Files::isRegularFile).toList()) {
                String nome = bin.getFileName().toString();
                if (nome.endsWith(".bin")) {
                    String chunk = nome.substring(0, nome.length() - 4);
                    if (Wire.chunkIdValido(chunk)) {
                        usados += Files.size(bin);
                        if (Files.isRegularFile(pasta.resolve(chunk + ".hdr"))) {
                            ids.add(chunk);
                        }
                    }
                }
            }
        }
        var eventos = eventos(pasta.resolveSibling("eventos-" + id + ".txt"));
        long maximo = eventos.stream().map(Evento::mensagem).filter(m -> m.startsWith("QUOTA-LIMITE;"))
                .mapToLong(m -> Long.parseLong(m.substring("QUOTA-LIMITE;".length())))
                .reduce((a, b) -> b).orElse(-1);
        long rejeicoes = eventos.stream().filter(e -> e.mensagem().startsWith("QUOTA ")).count();
        return new Replica(id, pasta, ids, usados, maximo, rejeicoes);
    }

    private static void durabilidade(Path lider, List<Registo> finais) throws IOException {
        System.out.println("\n1. Durabilidade");
        Path referencia = lider.resolve("registos-referencia.log");
        Path eventosReferencia = lider.resolve("eventos-referencia.txt");
        if (!Files.isRegularFile(referencia) || !Files.isRegularFile(eventosReferencia)) {
            System.out.println("Medição indisponível: guarda registos-referencia.log e eventos-referencia.txt.");
            return;
        }
        Set<Long> presentes = new java.util.HashSet<>();
        finais.forEach(r -> presentes.add(r.lsn()));
        var selados = new TreeMap<Long, String[]>();
        var duraveis = new java.util.HashSet<String>();
        for (Evento e : eventos(eventosReferencia)) {
            var match = SELADO.matcher(e.mensagem());
            if (match.matches()) {
                selados.put(Long.parseLong(match.group(2)), new String[] { match.group(1), match.group(3) });
            } else if (e.mensagem().startsWith("DURAVEL ")) {
                duraveis.add(e.mensagem().substring("DURAVEL ".length()));
            }
        }
        var nunca = new ArrayList<Long>();
        var semAck = new ArrayList<Long>();
        var comAck = new ArrayList<Long>();
        for (Registo r : registos(referencia)) {
            if (presentes.contains(r.lsn())) {
                continue;
            }
            var selado = selados.floorEntry(r.lsn());
            if (selado == null || Long.parseLong(selado.getValue()[1]) < r.lsn()) {
                nunca.add(r.lsn());
            } else if (duraveis.contains(selado.getValue()[0])) {
                comAck.add(r.lsn());
            } else {
                semAck.add(r.lsn());
            }
        }
        System.out.println("Nunca selados: " + nunca);
        System.out.println("Selados sem DURAVEL: " + semAck);
        System.out.println("Perdas de LSN que atingiram DURAVEL: " + comAck);
    }

    private static void replicacao(Path lider, List<Replica> replicas, int r) throws IOException {
        System.out.println("\n2. Replicação final, R=" + r);
        Path path = lider.resolve("catalogo.txt");
        var esperadas = new TreeMap<String, Set<String>>();
        if (Files.isRegularFile(path)) {
            for (EntradaCatalogo e : Catalog.deManifesto(Files.readAllBytes(path))) {
                esperadas.put(e.chunkId(), e.replicas());
            }
        }
        var reais = new HashMap<String, Set<String>>();
        for (Replica replica : replicas) {
            for (String chunk : replica.chunks()) {
                reais.computeIfAbsent(chunk, k -> new TreeSet<>()).add(replica.id());
            }
        }
        Set<String> chunks = new TreeSet<>(esperadas.keySet());
        chunks.addAll(reais.keySet());
        int menos = 0;
        int iguais = 0;
        int mais = 0;
        for (String chunk : chunks) {
            Set<String> disco = reais.getOrDefault(chunk, Set.of());
            System.out.println(chunk + " disco=" + disco + " catálogo=" + esperadas.get(chunk));
            if (disco.size() < r) {
                menos++;
            } else if (disco.size() == r) {
                iguais++;
            } else {
                mais++;
            }
        }
        System.out.println("<R=" + menos + " =R=" + iguais + " >R=" + mais);
    }

    private static void ocupacao(List<Replica> replicas) {
        System.out.println("\n3. Ocupação");
        var percentagens = new ArrayList<Double>();
        for (Replica r : replicas) {
            if (r.quota() <= 0) {
                System.out.println(r.id() + " usados=" + r.usados() + " quota=" + r.quota()
                        + " rejeições QUOTA=" + r.rejeicoesQuota());
                continue;
            }
            double percentual = 100.0 * r.usados() / r.quota();
            percentagens.add(percentual);
            System.out.printf(Locale.ROOT, "%s %d/%d (%.2f%%)%s, rejeições QUOTA=%d%n",
                    r.id(), r.usados(), r.quota(), percentual,
                    r.usados() > r.quota() ? " EXCEDE A QUOTA" : "", r.rejeicoesQuota());
        }
        if (!percentagens.isEmpty()) {
            double media = percentagens.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
            double variancia = percentagens.stream().mapToDouble(p -> Math.pow(p - media, 2)).average().orElseThrow();
            System.out.printf(Locale.ROOT, "Desvio-padrão: %.2f pontos percentuais%n", Math.sqrt(variancia));
        }
    }

    private static void reparacoes(Path falhas, List<Evento> eventos) throws IOException {
        System.out.println("\n4. Reparações");
        if (falhas == null) {
            System.out.println("Indica falhas.txt para medir os tempos.");
            return;
        }
        var secoes = new ArrayList<String[]>(linhas(falhas).stream().map(l -> l.split(";", -1)).toList());
        secoes.sort(java.util.Comparator.comparingLong(c -> Long.parseLong(c[1])));
        for (int i = 0; i < secoes.size(); i++) {
            String[] falha = secoes.get(i);
            String replica = falha[0];
            long inicio = Long.parseLong(falha[1]);
            long fim = i + 1 < secoes.size() ? Long.parseLong(secoes.get(i + 1)[1]) : Long.MAX_VALUE;
            long morta = -1;
            long primeira = -1;
            long ultimoAck = -1;
            Set<String> cobertos = new LinkedHashSet<>();
            Set<String> enviados = new LinkedHashSet<>();
            Set<String> concluidos = new LinkedHashSet<>();
            for (Evento e : eventos) {
                if (e.instante() >= fim) {
                    break;
                }
                String msg = e.mensagem();
                String[] c = msg.split("[ ;]+");
                if (c.length == 3 && c[0].equals("ACK") && c[2].equals(replica) && e.instante() < inicio) {
                    cobertos.add(c[1]);
                }
                if (e.instante() < inicio) {
                    continue;
                }
                if (msg.startsWith("ESTADO " + replica + " ") && msg.endsWith(" -> MORTA") && morta < 0) {
                    morta = e.instante();
                }
                if (morta >= 0 && c.length == 4 && c[0].equals("REPARACAO") && cobertos.contains(c[1])) {
                    enviados.add(c[1] + ";" + c[3]);
                    primeira = primeira < 0 ? e.instante() : primeira;
                }
                if (c.length == 3 && c[0].equals("ACK") && enviados.remove(c[1] + ";" + c[2])) {
                    ultimoAck = e.instante();
                    concluidos.add(c[1]);
                }
            }
            System.out.println(replica + " falha=" + inicio + " MORTA=" + formatar(morta)
                    + " primeiro REPARACAO=" + formatar(primeira) + " último ACK=" + formatar(ultimoAck)
                    + " chunks reparados=" + concluidos.size()
                    + (ultimoAck >= 0 ? " duração=" + (ultimoAck - primeira) + " ms" : ""));
        }
    }

    private static String formatar(long instante) {
        return instante < 0 ? "sem evento" : Long.toString(instante);
    }

    private static void zeroKnowledge(List<Registo> registos, List<Replica> replicas) throws IOException {
        System.out.println("\n5. Zero-knowledge");
        List<String> textos = registos.stream().map(Registo::texto)
                .filter(t -> t.codePointCount(0, t.length()) > 8).distinct().toList();
        if (textos.isEmpty()) {
            System.out.println("Sem textos com mais de oito caracteres para verificar.");
            return;
        }
        int ocorrencias = 0;
        for (Replica r : replicas) {
            try (var ficheiros = Files.walk(r.pasta())) {
                for (Path ficheiro : ficheiros.filter(Files::isRegularFile).toList()) {
                    String dados = new String(Files.readAllBytes(ficheiro), StandardCharsets.ISO_8859_1);
                    for (String texto : textos) {
                        String bytesUtf8 = new String(texto.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
                        if (dados.contains(bytesUtf8)) {
                            System.out.println("Texto do log encontrado em " + ficheiro);
                            ocorrencias++;
                            break;
                        }
                    }
                }
            }
        }
        System.out.println("Ficheiros com correspondência: " + ocorrencias);
    }

    private static void integridade(List<Evento> eventos) {
        System.out.println("\n6. Integridade");
        Map<String, Map<String, Integer>> contagens = new LinkedHashMap<>();
        for (Evento e : eventos) {
            String[] c = e.mensagem().split(";", -1);
            if (c.length == 3 && (c[0].equals("INTEGRIDADE") || c[0].equals("POSSE_FALHOU"))) {
                contagens.computeIfAbsent(c[2], k -> new TreeMap<>()).merge(c[0], 1, Integer::sum);
            }
        }
        System.out.println(contagens.isEmpty() ? "Sem eventos registados." : contagens);
    }
}
