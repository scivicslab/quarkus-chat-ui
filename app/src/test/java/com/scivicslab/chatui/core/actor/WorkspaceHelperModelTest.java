package com.scivicslab.chatui.core.actor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.core.provider.OneOffCall;
import com.scivicslab.chatui.core.provider.OneOffRequest;
import com.scivicslab.pojoactor.core.ActorRef;
import com.sun.net.httpserver.HttpServer;

/** The model the AI-workspace's Settings name, and what Auto makes of it ({@code ProjectDefaultAndHelperModel_261228_oo01}). */
class WorkspaceHelperModelTest {

    private final AtomicReference<String> body = new AtomicReference<>("{\"model\":\"named\"}");
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger reads = new AtomicInteger();
    private HttpServer workspace;
    private String url;

    @BeforeEach
    void startWorkspace() throws Exception {
        workspace = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        workspace.createContext(WorkspaceHelperModel.PATH, ex -> {
            reads.incrementAndGet();
            byte[] out = body.get().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status.get(), out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        workspace.start();
        url = "http://127.0.0.1:" + workspace.getAddress().getPort();
    }

    @AfterEach
    void stopWorkspace() {
        workspace.stop(0);
    }

    @Test
    void aChangeOnTheSettingsScreenIsReadWithoutARestart() {
        WorkspaceHelperModel model = new WorkspaceHelperModel(url + "/", Duration.ZERO);
        assertEquals("named", model.current());
        body.set("{\"model\":\"other\"}");
        assertEquals("other", model.current());
        body.set("{\"model\":\"\"}");
        assertNull(model.current());
    }

    @Test
    void theSettingIsNotReadAgainWhileTheLastReadingIsFresh() {
        WorkspaceHelperModel model = new WorkspaceHelperModel(url, Duration.ofMinutes(1));
        model.current();
        model.current();
        assertEquals(1, reads.get());
    }

    @Test
    void theLastValueStaysWhileTheWorkspaceDoesNotAnswer() {
        WorkspaceHelperModel model = new WorkspaceHelperModel(url, Duration.ZERO);
        model.current();
        status.set(500);
        assertEquals("named", model.current());
        workspace.stop(0);
        assertEquals("named", model.current());
    }

    @Test
    void withNoWorkspaceNoModelIsNamed() {
        assertNull(new WorkspaceHelperModel(null).current());
        assertNull(new WorkspaceHelperModel(" ").current());
        workspace.stop(0);
        assertNull(new WorkspaceHelperModel(url).current());
    }

    /** A helper provider that offers {@code models}, picks the first by itself, and answers with the model it asked. */
    private static ActorRef<LlmProvider> provider(String kind, String... models) {
        LlmProvider p = (LlmProvider) Proxy.newProxyInstance(LlmProvider.class.getClassLoader(), new Class<?>[] {LlmProvider.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAvailableModels" -> List.of(models).stream()
                            .map(m -> new LlmProvider.ModelEntry(m, kind, null)).toList();
                    case "prepareOneOff" -> {
                        String asked = ((OneOffRequest) args[0]).model();
                        String m = asked != null ? asked : models.length == 0 ? null : models[0];
                        yield m == null ? null : new OneOffCall(m, () -> kind + "/" + m);
                    }
                    default -> null;
                });
        return new ActorRef<>("helper-" + kind, p);
    }

    private HelperModels helpers(String... localModels) {
        Map<String, ActorRef<LlmProvider>> providers =
                Map.of("local", provider("local", localModels), "outside", provider("outside", "named", "cheap"));
        return new HelperModels("local", () -> List.of("outside", "local"), providers::get, new WorkspaceHelperModel(url));
    }

    private static String asked(HelperModels helpers, ModelChoice byProject) throws Exception {
        String waited = helpers.ask(byProject, OneOffRequest.waitedFor("x"), Duration.ofSeconds(5)).text();
        assertEquals(waited, helpers.askInBackground(byProject, OneOffRequest.inBackground("x", "test")).text());
        return waited;
    }

    @Test
    void autoAsksTheNamedModelAndSaysSo() throws Exception {
        HelperModels helpers = helpers("first", "named");
        assertEquals("local/named", asked(helpers, null));
        assertEquals(new ModelChoice("local", "named"), helpers.auto());
        assertEquals("local/first", asked(helpers, new ModelChoice("local", "first")));
    }

    @Test
    void aNamedModelNoLocalServerOffersLeavesAutoAsItWas() throws Exception {
        HelperModels helpers = helpers("first");
        assertEquals("local/first", asked(helpers, null));
        assertEquals(new ModelChoice("local", "first"), helpers.auto());
        assertEquals("outside/named", asked(helpers(), null), "with no local model at all, as before");
    }
}
