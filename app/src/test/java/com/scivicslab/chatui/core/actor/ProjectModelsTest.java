package com.scivicslab.chatui.core.actor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.scivicslab.chatui.agent.CreateChatTool;
import com.scivicslab.chatui.agent.ToolSet;
import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.core.provider.OneOffCall;
import com.scivicslab.chatui.core.provider.OneOffRequest;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.chatui.plugin.LlmProviderFactory;
import com.scivicslab.chatui.plugin.ProviderChoice;
import com.scivicslab.chatui.plugin.ProviderCreationContext;
import com.scivicslab.chatui.plugin.ProviderUnavailableException;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

/**
 * A project's Default model and Helper model ({@code ProjectDefaultAndHelperModel_261228_oo01}). These systems have no
 * local LLM server, so Auto falls to the first other provider that can do the helpers' work.
 */
class ProjectModelsTest {

    /** A provider kind with the models {@code small} and {@code large}; it notes which one each helper's call asked. */
    private static final class Kind implements LlmProviderFactory {
        final String kind;
        final boolean helps;
        final List<String> asked = new CopyOnWriteArrayList<>();
        /** Whether the kind's command is on this machine. */
        volatile boolean installed = true;

        Kind(String kind, boolean helps) {
            this.kind = kind;
            this.helps = helps;
        }

        @Override public String kind() { return kind; }
        @Override public List<ProviderChoice> choices() {
            return List.of(new ProviderChoice(kind, ToolSet.HARNESS, "The " + kind));
        }
        @Override public ToolSet defaultToolSet() { return ToolSet.HARNESS; }
        @Override public void requireUsable() {
            if (!installed) throw new ProviderUnavailableException("The " + kind + " is not installed", "Install it.");
        }
        @Override public LlmProvider create(ProviderCreationContext ctx) {
            return new LlmProvider() {
                private volatile String model = "small";
                @Override public String id() { return kind; }
                @Override public String displayName() { return kind; }
                @Override public List<ModelEntry> getAvailableModels() {
                    return List.of(new ModelEntry("small", kind, null), new ModelEntry("large", kind, null));
                }
                @Override public String getCurrentModel() { return model; }
                @Override public void setModel(String m) { model = m; }
                @Override public void cancel() {}
                @Override public void sendPrompt(String p, String m, Consumer<ChatEvent> e, ProviderContext c) {}
                @Override public boolean answersOneOffs() { return helps; }
                @Override public OneOffCall prepareOneOff(OneOffRequest r) {
                    if (!helps) return null;
                    String m = r.model() == null ? "small" : r.model();
                    return new OneOffCall(m, () -> {
                        asked.add(m);
                        return "answer of " + kind + "/" + m;
                    });
                }
            };
        }
    }

    private final Kind a = new Kind("kind-a", true);
    private final Kind b = new Kind("kind-b", true);
    private final Kind mute = new Kind("kind-mute", false);

    private void addKinds(ChatUiActorSystem system) {
        system.extraProviderFactories.addAll(List.of(mute, a, b));
    }

    private static String on(ChatUiActorSystem system, String project, String chat) throws Exception {
        return system.getProviderRef(project, chat).ask(p -> p.id() + "/" + p.getCurrentModel()).get(5, TimeUnit.SECONDS);
    }

    @Test
    void aChoiceIsAProviderAndAModelWhoseNameMayHoldSlashes() {
        assertEquals(new ModelChoice("openai-compat", "google/gemma-4"), ModelChoice.parse(" openai-compat/google/gemma-4 "));
        assertEquals("openai-compat/google/gemma-4", new ModelChoice("openai-compat", "google/gemma-4").toString());
        assertNull(ModelChoice.parse(" "));
        assertThrows(IllegalArgumentException.class, () -> ModelChoice.parse("haiku"));
        assertThrows(IllegalArgumentException.class, () -> ModelChoice.parse("claude/"));
        assertThrows(IllegalArgumentException.class, () -> ModelChoice.parse("/haiku"));
    }

    @Test
    void theHelpersAskTheModelTheProjectChose_andTheOtherOneAfterItIsChanged(@TempDir Path dir) throws Exception {
        try (SystemsOnOneLog systems = new SystemsOnOneLog(dir.resolve("log"))) {
            ChatUiActorSystem system = systems.start(this::addKinds);
            assertTrue(system.setProjectModel("project1", true, "kind-a/large").startsWith("ok:"));

            var translated = system.translate("project1", "01", "Hello", "ja");
            assertEquals("answer of kind-a/large", translated.text(), String.valueOf(translated.reason()));
            assertEquals("large", translated.model());

            assertTrue(system.setProjectModel("project1", true, "kind-b/small").startsWith("ok:"));
            assertEquals("answer of kind-b/small", system.translate("project1", "01", "Hello", "ja").text());
            assertEquals(List.of("large"), a.asked);
            assertEquals(List.of("small"), b.asked);
        }
    }

    @Test
    void autoWithoutALocalModelAsksTheFirstOtherProviderThatCanHelp(@TempDir Path dir) throws Exception {
        try (SystemsOnOneLog systems = new SystemsOnOneLog(dir.resolve("log"))) {
            ChatUiActorSystem system = systems.start(this::addKinds);
            assertEquals("answer of kind-a/small", system.translate("project1", "01", "Hello", "ja").text());

            var models = system.projectModels("project1");
            assertNull(models.helperModel());
            assertNull(models.defaultModel());
            assertEquals("The kind-a: small", models.helperAuto());
            assertTrue(models.options().contains(
                    new ChatUiActorSystem.ModelOption("kind-b/large", "The kind-b: large", true)), models.options().toString());
            assertTrue(models.options().contains(
                    new ChatUiActorSystem.ModelOption("kind-mute/small", "The kind-mute: small", false)));
        }
    }

    @Test
    void autoFollowsTheModelTheWorkspaceNames_andAProjectsOwnChoiceStaysFirst(@TempDir Path dir) throws Exception {
        // One server plays both: the AI-workspace's setting and an LLM server that offers two models.
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        List<String> asked = new CopyOnWriteArrayList<>();
        answer(server, "/api/settings/translation-model", body -> "{\"model\":\"named\"}");
        answer(server, "/v1/models", body -> "{\"data\":[{\"id\":\"first\"},{\"id\":\"named\"}]}");
        answer(server, "/v1/chat/completions", body -> {
            asked.add(new org.json.JSONObject(body).getString("model"));
            return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"bonjour\"},\"finish_reason\":\"stop\"}]}";
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        System.setProperty("chat-ui.workspace-url", url);
        try (SystemsOnOneLog systems = new SystemsOnOneLog(dir.resolve("log"))) {
            ChatUiActorSystem system = systems.start(s -> {
                addKinds(s);
                s.servers = List.of(url);
                s.defaultModel = "first";
            });
            assertEquals("Local LLM: named", system.projectModels("project1").helperAuto());
            system.translate("project1", "01", "Hello", "fr");
            assertEquals(List.of("named"), asked);

            assertTrue(system.setProjectModel("project1", true, "openai-compat/first").startsWith("ok:"));
            system.translate("project1", "01", "Hello", "fr");
            assertEquals(List.of("named", "first"), asked);
        } finally {
            System.clearProperty("chat-ui.workspace-url");
            server.stop(0);
        }
    }

    private static void answer(com.sun.net.httpserver.HttpServer server, String path,
                               java.util.function.UnaryOperator<String> reply) {
        server.createContext(path, ex -> {
            byte[] out = reply.apply(new String(ex.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
    }

    @Test
    void aChoiceThatCannotBeUsedIsRefusedAndTheOldOneStays() {
        ChatUiActorSystem system = new ChatUiActorSystem();
        addKinds(system);
        system.init();
        system.setProjectModel("project1", true, "kind-a/large");
        for (String wrong : List.of("nothing/small", "kind-a/none", "kind-mute/small", "large")) {
            assertTrue(system.setProjectModel("project1", true, wrong).startsWith("error:"), wrong);
            assertEquals("kind-a/large", system.helperModel("project1").toString());
        }
        assertTrue(system.setProjectModel("no-such-project", true, "kind-a/large").startsWith("error:"));
        assertTrue(system.setProjectModel("project1", false, "kind-mute/small").startsWith("ok:"),
                "a conversation can be on a provider that does not help");
        assertTrue(system.setProjectModel("project1", true, "").startsWith("ok:"));
        assertNull(system.helperModel("project1"));
    }

    @Test
    void bothChoicesSurviveARestartTogetherWithTheName(@TempDir Path dir) throws Exception {
        try (SystemsOnOneLog systems = new SystemsOnOneLog(dir.resolve("log"))) {
            ChatUiActorSystem first = systems.start(this::addKinds);
            first.setProjectModel("project1", false, "kind-b/large");
            first.setProjectModel("project1", true, "kind-a/small");
            first.setProjectName("project1", "Survey");

            ChatUiActorSystem second = systems.start(this::addKinds);
            assertEquals("kind-b/large", second.defaultModel("project1").toString());
            assertEquals("kind-a/small", second.helperModel("project1").toString());
            assertEquals("Survey", second.getProject("project1").ask(Project::getName).get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void onlyANewConversationStartsOnTheDefaultModel(@TempDir Path dir) throws Exception {
        try (SystemsOnOneLog systems = new SystemsOnOneLog(dir.resolve("log"))) {
            ChatUiActorSystem first = systems.start(this::addKinds);
            String before = first.createChat("project1");
            first.setProjectModel("project1", false, "kind-b/large");
            String after = first.createChat("project1");

            assertTrue(on(first, "project1", before).startsWith("openai-compat/"));
            assertEquals("kind-b/large", on(first, "project1", after));

            ChatUiActorSystem second = systems.start(this::addKinds);
            assertTrue(on(second, "project1", before).startsWith("openai-compat/"), on(second, "project1", before));
            assertEquals("kind-b/large", on(second, "project1", after));
        }
    }

    @Test
    void aProviderThatIsNotInstalledIsRefused_andTheConversationStaysWhereItWas() throws Exception {
        ChatUiActorSystem system = new ChatUiActorSystem();
        addKinds(system);
        system.init();
        system.setProjectModel("project1", false, "kind-a/small");
        b.installed = false;
        String told = "The kind-b is not installed. Install it.";

        assertEquals(told, assertThrows(ProviderUnavailableException.class,
                () -> system.setProvider("project1", "01", "kind-b", ToolSet.HARNESS)).getMessage());
        assertTrue(on(system, "project1", "01").startsWith("openai-compat/"));
        for (boolean helper : new boolean[] {false, true}) {
            assertEquals(told, assertThrows(ProviderUnavailableException.class,
                    () -> system.setProjectModel("project1", helper, "kind-b/small")).getMessage());
        }
        assertEquals("kind-a/small", system.defaultModel("project1").toString());
        assertNull(system.helperModel("project1"));

        IIActorSystem actors = (IIActorSystem) system.getChatSession("project1", "01").system();
        var made = CreateChatTool.made(actors, system, "project1", null, "kind-b", null, "none", null);
        assertEquals("error: create_chat failed: " + told + " (no conversation was created)", made.message());
    }

    @Test
    void withItsDefaultModelNotInstalledAProjectsNewConversationIsOnTheLocalModel(@TempDir Path dir) throws Exception {
        try (SystemsOnOneLog systems = new SystemsOnOneLog(dir.resolve("log"))) {
            ChatUiActorSystem first = systems.start(this::addKinds);
            first.setProjectModel("project1", false, "kind-b/large");
            String before = first.createChat("project1");
            assertTrue(first.defaultModelProblem("project1").isEmpty());
            b.installed = false;
            String after = first.createChat("project1");
            assertTrue(on(first, "project1", after).startsWith("openai-compat/"), on(first, "project1", after));
            assertEquals("The kind-b is not installed", first.defaultModelProblem("project1").orElseThrow().title());

            ChatUiActorSystem second = systems.start(this::addKinds);
            assertEquals("kind-b/large", on(second, "project1", before), "a restart keeps the provider of a conversation");
        }
    }

    @Test
    void createChatWithoutAProviderUsesTheDefaultModel_andANamedOneWins() throws Exception {
        ChatUiActorSystem system = new ChatUiActorSystem();
        addKinds(system);
        system.init();
        IIActorSystem actors = (IIActorSystem) system.getChatSession("project1", "01").system();
        String none = CreateChatTool.create(actors, system, "project1", null, null);
        assertTrue(none.contains("no claude provider"), none);

        system.setProjectModel("project1", false, "kind-b/large");
        var byDefault = CreateChatTool.made(actors, system, "project1", null, null, null, "none", null);
        assertTrue(byDefault.message().startsWith("ok:"), byDefault.message());
        assertEquals("kind-b/large", on(system, "project1", byDefault.chatName().replace("project1/chat-", "")));

        var otherModel = CreateChatTool.made(actors, system, "project1", null, null, "small", "none", null);
        assertEquals("kind-b/small", on(system, "project1", otherModel.chatName().replace("project1/chat-", "")));

        var named = CreateChatTool.made(actors, system, "project1", null, "kind-b", null, "none", null);
        assertTrue(named.message().startsWith("ok:"), named.message());
        assertEquals("kind-b/small", on(system, "project1", named.chatName().replace("project1/chat-", "")),
                "the provider named without a model gives its own default");
        assertFalse(a.asked.contains("large"));
    }
}
