import tpf.ReplicaService;

// Entrega o token ao JAR sem o incluir na linha de comando.
class RegistarReplica {
    public static void main(String[] args) throws Exception {
        String token = System.getenv("SDT_E203_TOKEN_REGISTO");
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("Falta o token de registo da replica.");
        }
        ReplicaService.main(new String[]{args[0], args[1], args[2], token});
    }
}
