package tpf;

import gnu.trove.map.hash.TLongObjectHashMap;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import net.dv8tion.jda.api.utils.data.DataObject;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

// Usa o evento e os métodos de resposta da JDA. Os proxies fornecem os
// dados da interação e recolhem as respostas sem acesso ao Discord.
final class InteracaoTeste {
    record Resposta(String texto, boolean efemera) {
    }

    private final CompletableFuture<Resposta> resposta = new CompletableFuture<>();
    private final CompletableFuture<String> edicao = new CompletableFuture<>();
    private String texto;
    private boolean efemera;

    InteracaoTeste(LeaderBot bot, String comando, boolean admin, OptionMapping... opcoes) {
        Role papel = proxy(Role.class, (obj, metodo, args) -> switch (metodo.getName()) {
            case "getName" -> admin ? "admin-arquivo" : "membro";
            default -> throw new AssertionError(metodo);
        });
        Member membro = proxy(Member.class, (obj, metodo, args) -> switch (metodo.getName()) {
            case "getRoles" -> List.of(papel);
            default -> throw new AssertionError(metodo);
        });
        MessageChannelUnion canal = proxy(MessageChannelUnion.class, (obj, metodo, args) -> switch (metodo.getName()) {
            case "getName" -> "arquivo";
            case "getIdLong" -> 2L;
            default -> throw new AssertionError(metodo);
        });
        User utilizador = proxy(User.class, (obj, metodo, args) -> switch (metodo.getName()) {
            case "getIdLong" -> 1L;
            default -> throw new AssertionError(metodo);
        });
        var interacao = proxy(SlashCommandInteraction.class, (obj, metodo, args) -> switch (metodo.getName()) {
            case "getName" -> comando;
            case "getMember" -> membro;
            case "getChannel" -> canal;
            case "getUser" -> utilizador;
            case "getOptions" -> List.of(opcoes);
            case "deferReply" -> reply();
            default -> throw new AssertionError(metodo);
        });
        bot.onSlashCommandInteraction(new SlashCommandInteractionEvent(null, 0, interacao));
    }

    static OptionMapping opcao(String nome, OptionType tipo, Object valor) {
        var data = DataObject.empty().put("name", nome).put("type", tipo.getKey()).put("value", valor);
        return new OptionMapping(data, new TLongObjectHashMap<>(), null, null);
    }

    Resposta resposta() throws Exception {
        return resposta.get(5, TimeUnit.SECONDS);
    }

    String edicao() throws Exception {
        return edicao.get(5, TimeUnit.SECONDS);
    }

    private ReplyCallbackAction reply() {
        return proxy(ReplyCallbackAction.class, (obj, metodo, args) -> switch (metodo.getName()) {
            case "setContent" -> {
                texto = (String) args[0];
                yield obj;
            }
            case "setEphemeral" -> {
                efemera = (boolean) args[0];
                yield obj;
            }
            case "queue" -> {
                resposta.complete(new Resposta(texto, efemera));
                concluir(args, hook());
                yield null;
            }
            default -> throw new AssertionError(metodo);
        });
    }

    private InteractionHook hook() {
        return proxy(InteractionHook.class, (obj, metodo, args) -> switch (metodo.getName()) {
            case "editOriginal" -> editar((String) args[0]);
            default -> throw new AssertionError(metodo);
        });
    }

    private WebhookMessageEditAction<?> editar(String conteudo) {
        return proxy(WebhookMessageEditAction.class, (obj, metodo, args) -> switch (metodo.getName()) {
            case "queue" -> {
                edicao.complete(conteudo);
                concluir(args, null);
                yield null;
            }
            default -> throw new AssertionError(metodo);
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> void concluir(Object[] argumentos, T valor) {
        if (argumentos != null && argumentos.length > 0 && argumentos[0] != null) {
            ((Consumer<T>) argumentos[0]).accept(valor);
        }
    }

    private static <T> T proxy(Class<T> tipo, InvocationHandler comportamento) {
        return tipo.cast(Proxy.newProxyInstance(tipo.getClassLoader(), new Class<?>[]{tipo}, comportamento));
    }
}
