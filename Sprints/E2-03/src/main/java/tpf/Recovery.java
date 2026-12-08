package tpf;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletionException;

final class Recovery {
    record Carga(Sealed sealed, List<Registo> registos, String replica) {
    }

    record Resultado(List<Registo> registos, Set<String> replicas, List<String> integridade,
                     List<String> intervalosEmFalta) {
    }

    private record Manifesto(long versao, List<EntradaCatalogo> entradas) {
    }

    private final EscritaReplicada escrita;

    Recovery(EscritaReplicada escrita) {
        this.escrita = escrita;
    }

    ChunkCrypto crypto() throws IOException {
        return new ChunkCrypto(Files.readAllBytes(escrita.pasta.resolve("master.key")));
    }

    Carga pedirChunk(EntradaCatalogo e, boolean apenasVivas, List<String> integridade) throws IOException {
        if (e.replicas().isEmpty()) {
            return null;
        }
        ChunkCrypto chave = crypto();
        for (String id : escrita.rede.ordenar(e.replicas(), apenasVivas)) {
            try {
                String[] c = escrita.naFila(() -> escrita.rede.pedir(id, "DATA", e.chunkId()))
                        .thenCompose(resposta -> resposta).join();
                if (c == null) {
                    continue;
                }
                Sealed sealed = lerEnvelope(c, 3);
                List<Registo> registos = Chunk.ler(chave.open(sealed));
                validarIntervalo(e, sealed, registos);
                return new Carga(sealed, registos, id);
            } catch (CompletionException x) {
                if (!(x.getCause() instanceof IllegalArgumentException)) {
                    throw x;
                }
            } catch (IOException | GeneralSecurityException | IllegalArgumentException x) {
                // A resposta chegou, mas o conteúdo falhou uma das validações.
            }
            integridade.add(e.chunkId() + " em " + id);
            escrita.naFila(() -> escrita.rede.invalida(e.chunkId(), id, "INTEGRIDADE")).join();
        }
        return null;
    }

    static Sealed lerEnvelope(String[] campos, int inicio) throws GeneralSecurityException {
        String id = campos[inicio];
        byte[] dados = Wire.deBase64(campos[inicio + 4]);
        if (!Wire.chunkIdValido(id) || !Wire.hash(dados).equals(id)) {
            throw new GeneralSecurityException("O hash do envelope não coincide.");
        }
        return Sealed.ler(id, String.join(";", campos[inicio + 1], campos[inicio + 2],
                campos[inicio + 3]), dados);
    }

    private static void validarIntervalo(EntradaCatalogo e, Sealed sealed, List<Registo> registos)
            throws IOException {
        if (registos.isEmpty() || sealed.cifrado().length != e.tamanho()
                || registos.get(0).lsn() != e.lsnDe()
                || registos.get(registos.size() - 1).lsn() != e.lsnAte()) {
            throw new IOException("O chunk diverge do intervalo no catálogo.");
        }
        for (int i = 1; i < registos.size(); i++) {
            if (registos.get(i).lsn() != registos.get(i - 1).lsn() + 1) {
                throw new IOException("Sequência de LSN inválida dentro do chunk.");
            }
        }
    }

    Resultado recuperar(long de, long ate) throws IOException {
        if (de < 1 || ate < de) {
            throw new IllegalArgumentException("Intervalo inválido.");
        }
        var registos = new java.util.TreeMap<Long, Registo>();
        var replicas = new LinkedHashSet<String>();
        var integridade = new ArrayList<String>();
        for (EntradaCatalogo e : escrita.catalogo().entradas()) {
            if (e.lsnAte() < de || e.lsnDe() > ate) {
                continue;
            }
            Carga carga = pedirChunk(e, false, integridade);
            if (carga == null) {
                escrita.evento("ERRO;RECUPERAR;" + e.chunkId());
            } else {
                replicas.add(carga.replica());
                for (Registo r : carga.registos()) {
                    if (r.lsn() >= de && r.lsn() <= ate) {
                        registos.put(r.lsn(), r);
                    }
                }
            }
        }
        var emFalta = new ArrayList<String>();
        long esperado = de;
        for (long lsn : registos.keySet()) {
            if (lsn > esperado) {
                emFalta.add(intervalo(esperado, lsn - 1));
            }
            if (lsn == ate) {
                return new Resultado(List.copyOf(registos.values()), replicas, integridade, emFalta);
            }
            esperado = lsn + 1;
        }
        emFalta.add(intervalo(esperado, ate));
        return new Resultado(List.copyOf(registos.values()), replicas, integridade, emFalta);
    }

    private static String intervalo(long de, long ate) {
        return de == ate ? Long.toString(de) : de + "–" + ate;
    }

    static byte[] serializarManifesto(long versao, byte[] catalogo) {
        return ByteBuffer.allocate(Math.addExact(Long.BYTES, catalogo.length))
                .putLong(versao).put(catalogo).array();
    }

    private Manifesto abrirManifesto(String mensagem, ChunkCrypto crypto)
            throws GeneralSecurityException, IOException {
        String[] c = Wire.Tipo.MANIFESTO.decode(mensagem);
        long declarada = Long.parseLong(c[1]);
        ByteBuffer bytes = ByteBuffer.wrap(crypto.open(lerEnvelope(c, 2)));
        if (declarada <= 0 || bytes.remaining() < Long.BYTES || bytes.getLong() != declarada) {
            throw new IOException("Versão exterior e versão autenticada divergem.");
        }
        byte[] corpo = new byte[bytes.remaining()];
        bytes.get(corpo);
        return new Manifesto(declarada, Catalog.deManifesto(corpo));
    }

    void recuperarTudo() throws IOException, InterruptedException {
        ChunkCrypto chave = crypto();
        long fim = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Wire.ESPERA_MANIFESTO_MS);
        do {
            escrita.naFila(() -> {
                escrita.rede.pedirManifestos();
                return null;
            }).join();
            // Uma réplica pode ainda estar a ligar-se quando sai o primeiro pedido.
            long restante = fim - System.nanoTime();
            if (restante > 0) {
                TimeUnit.NANOSECONDS.sleep(Math.min(restante, TimeUnit.SECONDS.toNanos(1)));
            }
        } while (System.nanoTime() < fim);

        Manifesto melhor = null;
        for (var resposta : escrita.naFila(escrita.rede::fecharManifestos).join()) {
            try {
                Manifesto manifesto = abrirManifesto(resposta.texto(), chave);
                if (melhor == null || manifesto.versao() > melhor.versao()) {
                    if (melhor != null) {
                        escrita.evento("MANIFESTO-IGNORADO;" + melhor.versao());
                    }
                    melhor = manifesto;
                    if (Wire.falha(5)) {
                        break;
                    }
                } else {
                    escrita.evento("MANIFESTO-IGNORADO;" + manifesto.versao());
                }
            } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
                escrita.evento("INTEGRIDADE;manifesto;" + resposta.replica());
            }
        }
        if (melhor == null) {
            throw new IOException("Nenhum manifesto autenticado. Mantém as réplicas e a chave original.");
        }

        escrita.naFila(() -> {
            escrita.rede.pedirInventarios();
            return null;
        }).join();
        TimeUnit.MILLISECONDS.sleep(Wire.ACK_TIMEOUT_MS);
        var inventarios = escrita.naFila(escrita.rede::inventarios).join();
        var finais = new ArrayList<EntradaCatalogo>();
        var chunks = new LinkedHashMap<String, Sealed>();
        var log = new StringBuilder();
        long proximo = 1;
        for (EntradaCatalogo e : melhor.entradas().stream()
                .sorted(Comparator.comparingLong(EntradaCatalogo::lsnDe)).toList()) {
            var copias = new LinkedHashSet<>(e.replicas());
            inventarios.forEach((id, ids) -> {
                if (ids.contains(e.chunkId())) {
                    copias.add(id);
                } else {
                    copias.remove(id);
                }
            });
            var invalidas = new ArrayList<String>();
            Carga carga = pedirChunk(Catalog.comCopias(e, copias), false, invalidas);
            for (String invalida : invalidas) {
                copias.remove(invalida.substring(invalida.lastIndexOf(' ') + 1));
            }
            if (carga == null) {
                if (e.estado() == EntradaCatalogo.Estado.DURAVEL) {
                    throw new IOException("Chunk DURAVEL indisponível: " + e.chunkId());
                }
                escrita.evento("ERRO;RECUPERAR;SELADO;" + e.chunkId());
                continue;
            }
            if (e.lsnDe() != proximo) {
                throw new IOException("Lacuna no arquivo: esperado LSN " + proximo + ", chegou " + e.lsnDe());
            }
            chunks.put(e.chunkId(), carga.sealed());
            finais.add(Catalog.comCopias(e, copias));
            for (Registo r : carga.registos()) {
                log.append(r.linhaDoLog()).append('\n');
                proximo = r.lsn() + 1;
            }
        }

        Files.createDirectories(escrita.selados);
        // O catálogo é o último ficheiro publicado e marca o restauro concluído.
        for (Sealed s : chunks.values()) {
            ArquivosAtomicos.publicar(escrita.selados.resolve(s.id() + ".hdr"),
                    s.cabecalho().getBytes(StandardCharsets.UTF_8));
            ArquivosAtomicos.publicar(escrita.selados.resolve(s.id() + ".bin"), s.cifrado());
        }
        // Uma tentativa interrompida antes do catálogo pode ter preparado outros pares.
        try (var ficheiros = Files.list(escrita.selados)) {
            for (var ficheiro : ficheiros.toList()) {
                String nome = ficheiro.getFileName().toString();
                if ((nome.endsWith(".hdr") || nome.endsWith(".bin"))
                        && !chunks.containsKey(nome.substring(0, nome.length() - 4))) {
                    Files.delete(ficheiro);
                }
            }
        }
        ArquivosAtomicos.publicar(escrita.pasta.resolve("registos.log"), log.toString().getBytes(StandardCharsets.UTF_8));
        ArquivosAtomicos.publicar(escrita.pasta.resolve("versao-manifesto.txt"),
                Long.toString(melhor.versao()).getBytes(StandardCharsets.UTF_8));
        escrita.catalogo().substituirTudo(finais);
        escrita.evento("RECUPERADO;" + (proximo == 1 ? 0 : 1) + ";" + (proximo - 1) + ";" + (proximo - 1));
        escrita.naFila(() -> {
            escrita.rede.concluirRecuperacao();
            return null;
        }).join();
    }
}
