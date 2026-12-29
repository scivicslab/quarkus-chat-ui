package com.scivicslab.chatui.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.scivicslab.chatui.core.provider.PersistedLog;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.chatui.core.rest.ModelUsage;
import com.scivicslab.chatui.core.rest.TokenUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Turns of a Codex conversation against a script that stands for {@code codex app-server}. */
class CodexProviderExecutionTest {

    @Test
    void theProcessAndTheThreadServeEveryPromptAndANewProviderResumesTheThread(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir).on("turn/start", "begin; say \"T$turn\"; finish");
        CodexProvider provider = provider(dir, fake, null);

        assertEquals("T1", answer(prompt(provider, "first prompt")));
        assertEquals("thread-1", provider.getSessionId());
        assertEquals("T2", answer(prompt(provider, "second prompt")));
        assertEquals(1, fake.starts().size(), "one process served both prompts");
        assertEquals("first prompt", fake.received("turn/start").get(0).path("input").path(0).path("text").asText());
        assertEquals("danger-full-access", fake.received("thread/start").get(0).path("sandbox").asText());
        assertEquals("never", fake.received("thread/start").get(0).path("approvalPolicy").asText());
        assertEquals(dir.toString(), fake.received("thread/start").get(0).path("cwd").asText());
        provider.cancel();

        CodexProvider restarted = provider(dir, fake, null);
        assertEquals("T1", answer(prompt(restarted, "third prompt")));
        assertEquals("thread-1", fake.received("thread/resume").get(0).path("threadId").asText());
        assertEquals(1, fake.received("thread/start").size());
        restarted.cancel();
    }

    @Test
    void textArrivesAsItIsWrittenAndTheResultCarriesTheTokensAndTheWindow(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir).on("turn/start",
                "begin; say one; tokens 100 60 5; say two; while [ ! -f \"$here/go\" ]; do sleep 0.02; done; tokens 130 100 7; finish");
        CodexProvider provider = provider(dir, fake, null);
        List<ChatEvent> events = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> turn = start(provider, events);

        Waits.await(10_000, "the text of a turn that has not ended", () -> answer(events).equals("one\n\ntwo"));
        assertFalse(turn.isDone());
        Files.createFile(dir.resolve("go"));
        Waits.join(turn, 10_000, "the turn");

        ChatEvent result = events.getLast();
        assertEquals("result", result.type());
        assertEquals(new TokenUsage(40, 0, 60, 12), result.usage(), "the first request's input, the output of both");
        assertEquals(new ModelUsage("gpt-default", 258_400, 0), result.modelUsage());
        assertEquals(258_400, provider.contextWindowTokens());
        provider.setModel("another");
        assertEquals(-1, provider.contextWindowTokens(), "the window belongs to the model that was used");
        provider.cancel();
    }

    @Test
    void processFailureSurfacesStderrAndStillEndsTheTurn(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir).on("initialize", "echo 'login required' >&2; exit 1");
        List<ChatEvent> events = prompt(provider(dir, fake, null), "hello");
        assertTrue(events.stream().anyMatch(e -> "error".equals(e.type()) && e.content().contains("login required")), events.toString());
        assertEquals("result", events.getLast().type());
    }

    @Test
    void aProcessThatDiesInATurnEndsItWithItsStderrAndTheNextPromptStartsAnother(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir).on("turn/start",
                "if [ -f \"$here/died\" ]; then begin; say BACK; finish; else begin; touch \"$here/died\"; echo 'it broke' >&2; exit 3; fi");
        CodexProvider provider = provider(dir, fake, null);
        List<ChatEvent> events = prompt(provider, "hello");
        assertTrue(events.stream().anyMatch(e -> "error".equals(e.type()) && e.content().contains("it broke")), events.toString());
        assertEquals("result", events.getLast().type());
        assertEquals("BACK", answer(prompt(provider, "again")));
        provider.cancel();
    }

    @Test
    void aFailedTurnShowsItsErrorOnce(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir).on("turn/start", "begin; notify error ',\"error\":{\"message\":\"usage limit reached\"},\"willRetry\":false'\n"
                + "ended failed ',\"error\":{\"message\":\"usage limit reached\"}'");
        CodexProvider provider = provider(dir, fake, null);
        List<ChatEvent> events = prompt(provider, "hello");
        assertEquals(List.of("usage limit reached"), events.stream().filter(e -> "error".equals(e.type())).map(ChatEvent::content).toList());
        assertEquals("result", events.getLast().type());
        provider.cancel();
    }

    @Test
    void missingResumeThreadIsRetriedOnceAsAFreshConversation(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir)
                .on("thread/resume", "refuse 'no rollout found for thread id stale-thread'")
                .on("turn/start", "begin; say RECOVERED; finish");
        CodexProvider provider = provider(dir, fake, null);
        provider.handleCommand("/session stale-thread");

        List<ChatEvent> events = prompt(provider, "retry me");

        assertEquals("thread-1", provider.getSessionId());
        assertEquals("RECOVERED", answer(events));
        assertFalse(events.stream().anyMatch(e -> "error".equals(e.type())), events.toString());
        provider.cancel();
    }

    @Test
    void unsupportedSavedModelFallsBackToTheCodexDefault(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir).on("turn/start", """
                begin
                if [[ $line == *obsolete-model* ]]; then
                  ended failed ',"error":{"message":"The model is not supported when using Codex","codexErrorInfo":"modelNotFound"}'
                else say DEFAULT_OK; finish; fi""");
        CodexProvider provider = provider(dir, fake, "obsolete-model");

        List<ChatEvent> events = prompt(provider, "retry model");

        assertEquals("gpt-default", provider.getCurrentModel());
        assertEquals("gpt-default", fake.received("turn/start").get(1).path("model").asText());
        assertEquals("DEFAULT_OK", answer(events));
        assertFalse(events.stream().anyMatch(e -> "error".equals(e.type())), events.toString());
        provider.cancel();
    }

    @Test
    void theModelAndTheEffortGoWithTheNextTurnAndAnUnsetEffortIsTheModelsDefault(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir);
        CodexProvider provider = provider(dir, fake, null);
        prompt(provider, "one");
        provider.handleCommand("/model gpt-other");
        provider.handleCommand("/effort low");
        prompt(provider, "two");
        provider.setEffort("");
        prompt(provider, "three");

        List<JsonNode> turns = fake.received("turn/start");
        assertTrue(turns.get(0).path("model").isMissingNode() && turns.get(0).path("effort").isMissingNode(), turns.toString());
        assertEquals("gpt-other low", turns.get(1).path("model").asText() + " " + turns.get(1).path("effort").asText());
        assertEquals("high", turns.get(2).path("effort").asText(), "Codex keeps an effort until told another");
        assertEquals(1, fake.starts().size());
        assertFalse(provider.capabilities().supportsInteractivePrompts());
        assertTrue(provider.capabilities().supportsImages());
        provider.cancel();
    }

    @Test
    void imageDataUrlIsPassedAsAnExistingImageFile(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir).on("turn/start", """
                [[ $line =~ \\"localImage\\",\\"path\\":\\"([^\\"]+)\\" ]]
                if [ -f "${BASH_REMATCH[1]}" ]; then answer=IMAGE_OK; else answer=IMAGE_MISSING; fi
                begin; say $answer; finish""");
        CodexProvider provider = provider(dir, fake, null);
        List<ChatEvent> events = new CopyOnWriteArrayList<>();
        String image = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";

        provider.sendPrompt("inspect", null, events::add, new ProviderContext(null, List.of(image), false, () -> { }));

        assertEquals("IMAGE_OK", answer(events));
        Path passed = Path.of(fake.received("turn/start").get(0).path("input").path(1).path("path").asText());
        assertFalse(Files.exists(passed), "the file is removed after the turn");
        provider.cancel();
    }

    @Test
    void aCancelInterruptsTheTurnAndTheNextPromptResumesTheThread(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir).on("turn/start", "begin; say \"T$turn\"; [[ $line == *again* ]] && finish");
        CodexProvider provider = provider(dir, fake, null);
        List<ChatEvent> events = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> turn = start(provider, events);
        Waits.await(10_000, "the turn's text", () -> answer(events).equals("T1"));

        provider.cancel();
        Waits.join(turn, 10_000, "the cancelled turn");

        assertEquals("turn-1", fake.received("turn/interrupt").get(0).path("turnId").asText());
        assertFalse(events.stream().anyMatch(e -> "error".equals(e.type())), events.toString());
        assertFalse(provider.processAlive());
        assertEquals("T1", answer(prompt(provider, "again")));
        assertEquals("thread-1", fake.received("thread/resume").get(0).path("threadId").asText());
        provider.cancel();
    }

    @Test
    void compactRunsOnTheThreadAndTheConversationGoesOn(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir).on("thread/compact/start", "begin; finish");
        CodexProvider provider = provider(dir, fake, null);
        assertTrue(provider.isExchangeWithBackend("/compact"));
        assertEquals("No active session.", provider.handleCommand("/compact").getFirst().content());
        prompt(provider, "one");
        assertEquals("Compacted.", provider.handleCommand("/compact").getFirst().content());
        assertEquals("thread-1", fake.received("thread/compact/start").get(0).path("threadId").asText());
        assertEquals("OK", answer(prompt(provider, "two")));
        assertEquals(1, fake.starts().size());
        provider.cancel();
    }

    @Test
    void theInstructionsAreTheThreadsAndChangedOnesReopenIt(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir);
        CodexProvider provider = provider(dir, fake, null);
        provider.setSystemMessage("be brief");
        prompt(provider, "one");
        provider.setSystemMessage("be brief");
        prompt(provider, "two");
        assertEquals("be brief", fake.received("thread/start").get(0).path("developerInstructions").asText());
        assertEquals(0, fake.received("thread/resume").size());
        provider.setSystemMessage("be long");
        prompt(provider, "three");
        assertEquals("be long", fake.received("thread/resume").get(0).path("developerInstructions").asText());
        provider.cancel();
    }

    @Test
    void theConfiguredSandboxIsTheThreads(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir);
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 1, "sonnet", null, dir, "workspace-write");
        CodexProvider provider = new CodexProvider(settings, "project", "chat", dir, List.of(fake.write().toString()));
        prompt(provider, "one");
        assertEquals("workspace-write", fake.received("thread/start").get(0).path("sandbox").asText());
        provider.cancel();
    }

    @Test
    void theThreadsHistoryIsReadBackOldestFirst(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir).on("thread/items/list", """
                if [[ $line == *cursor* ]]; then
                  reply '{"data":[{"startedAtMs":1,"completedAtMs":1,"item":{"type":"userMessage","content":[{"type":"text","text":"question"}]}}],"nextCursor":null}'
                else
                  reply '{"data":[{"startedAtMs":4,"completedAtMs":5,"item":{"type":"agentMessage","text":"answer"}},{"startedAtMs":2,"completedAtMs":3,"item":{"type":"commandExecution","id":"c","command":"ls","aggregatedOutput":"files","exitCode":0,"status":"completed"}}],"nextCursor":"next"}'
                fi""");
        CodexProvider provider = provider(dir, fake, null);
        assertTrue(provider.persistedLog(10, Long.MAX_VALUE).entries().isEmpty(), "no thread yet");
        provider.handleCommand("/session thread-9");
        PersistedLog log = provider.persistedLog(10, Long.MAX_VALUE);
        assertEquals(List.of("user", "tool_use", "tool_result", "assistant"), log.entries().stream().map(PersistedLog.Entry::type).toList(), log.note());
        assertEquals("history:codex", log.source());
        assertEquals("thread-9", fake.received("thread/items/list").get(0).path("threadId").asText());
        assertEquals(List.of("files", "answer"), provider.persistedLog(2, Long.MAX_VALUE).entries().stream().map(PersistedLog.Entry::text).toList());
        assertEquals(List.of("question"), provider.persistedLog(10, 2).entries().stream().map(PersistedLog.Entry::text).toList());
    }

    private static List<ChatEvent> prompt(CodexProvider provider, String text) {
        List<ChatEvent> events = new CopyOnWriteArrayList<>();
        provider.sendPrompt(text, null, events::add, ProviderContext.simple(null));
        return events;
    }

    private static CompletableFuture<Void> start(CodexProvider provider, List<ChatEvent> events) {
        return CompletableFuture.runAsync(() -> provider.sendPrompt("hello", null, events::add, ProviderContext.simple(null)),
                command -> Thread.ofVirtual().start(command));
    }

    private static String answer(List<ChatEvent> events) {
        return String.join("", events.stream().filter(e -> "delta".equals(e.type())).map(ChatEvent::content).toList());
    }

    private static CodexProvider provider(Path dir, FakeCodex fake, String model) throws Exception {
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 1, "sonnet", model, dir);
        return new CodexProvider(settings, "project", "chat", dir, List.of(fake.write().toString()));
    }
}
