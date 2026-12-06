package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.chatui.kernel.BlockingJob;
import com.scivicslab.chatui.plugin.ConversationMcp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A harness CLI's call to a tool of chat-ui's MCP server is parked into the conversation's agent loop (tasks/todo.md,
 * "Shrinking the composed prompt"): the running prompt ends as suspended with the call, the CLI waits, the call's result
 * goes back as the MCP response, and the prompt goes on to the CLI's result. When the conversation's turn ends first, the
 * call is told so and the CLI's turn is stopped. The fake CLIs stand for the MCP request with a named pipe: the test writes
 * the result the CLI would have received into it. The settle timers run on a clock the test moves, and the test waits only
 * for the job that reads the fake CLI's output, which ends when the CLI exits.
 */
class ParkedCallTest {

    private final ManualDelays delays = new ManualDelays();

    private static Path script(Path dir, String name, String body) throws Exception {
        Path script = dir.resolve(name);
        Files.writeString(script, "#!/bin/bash\n" + body);
        assertTrue(script.toFile().setExecutable(true));
        return script;
    }

    /** A named pipe: the fake CLI's read of it blocks until the test writes the line. */
    private static Path pipe(Path dir, String name) throws Exception {
        Path pipe = dir.resolve(name);
        assertEquals(0, new ProcessBuilder("mkfifo", pipe.toString()).start().onExit().get().exitValue());
        return pipe;
    }

    private static final String RESULT = "echo '{\"type\":\"result\",\"subtype\":\"success\",\"result\":\"\",\"session_id\":\"s1\"}'\n";

    /** What Claude Code writes at the end of an interrupted turn (observed with claude 2.1.331). */
    private static final String INTERRUPTED_RESULT = "echo '{\"type\":\"result\",\"subtype\":\"error_during_execution\","
            + "\"is_error\":true,\"stop_reason\":\"tool_use\",\"session_id\":\"s1\"}'\n";

    private static String assistant(String textExpression) {
        return "echo \"{\\\"type\\\":\\\"assistant\\\",\\\"message\\\":{\\\"role\\\":\\\"assistant\\\",\\\"content\\\":"
                + "[{\\\"type\\\":\\\"text\\\",\\\"text\\\":\\\"" + textExpression + "\\\"}]}}\"\n";
    }

    private CliProcess claude(Path cli) {
        return new CliProcess(cli.toString(), "UNUSED_KEY", CliConfig.defaults(null), delays);
    }

    /** Sends the prompt and parks one call on its turn; the turn ends as suspended once the settle time has passed. */
    private static StreamEvent suspendOnACall(CliProcess process, ManualDelays delays, TurnRecorder turn, String tool,
                                              String arguments, List<String> answers) {
        process.sendPrompt("compute", turn);
        process.park(tool, arguments, answers::add);
        process.sync();
        delays.advance(CliProcess.PARK_SETTLE_MS);
        process.sync();
        assertEquals(List.of(CliProcess.SUSPENDED), turn.statuses());
        return turn.events.stream().filter(e -> StreamEvent.PARKED_CALL.equals(e.type())).findFirst().orElseThrow();
    }

    @Test
    void aParkedCallSuspendsThePromptAndItsResultResumesIt(@TempDir Path dir) throws Exception {
        Path answer = pipe(dir, "answer");
        Path cli = script(dir, "fake-claude", "read line\nread got < '" + answer + "'\n"
                + assistant("got $got") + RESULT);
        CliProcess process = claude(cli);
        TurnRecorder turn = new TurnRecorder();
        List<String> answers = new CopyOnWriteArrayList<>();

        StreamEvent parked = suspendOnACall(process, delays, turn, "calc", "{\"expression\":\"23*47\"}", answers);
        assertTrue(process.isSuspended());
        assertEquals("calc", parked.toolName());
        assertEquals("{\"expression\":\"23*47\"}", parked.content());
        assertTrue(answers.isEmpty(), "the CLI waits until the conversation has run the call");

        process.answer(parked.toolUseId(), "1081");
        assertEquals(List.of("1081"), answers);
        BlockingJob<Void> reader = process.readerJob();
        TurnRecorder resumed = new TurnRecorder();
        process.resume(resumed);
        assertFalse(process.isSuspended());
        Files.writeString(answer, answers.get(0) + "\n");
        reader.result().get(10, TimeUnit.SECONDS);
        process.sync();
        assertEquals(List.of("got 1081"), resumed.contents());
        assertEquals(List.of(0), resumed.statuses());
    }

    @Test
    void theEndOfTheTurnAnswersTheParkedCallAndInterruptsTheCli(@TempDir Path dir) throws Exception {
        Path control = dir.resolve("control");
        Path release = pipe(dir, "release");
        Path cli = script(dir, "fake-claude", "read line\n"
                + "read ctl\necho \"$ctl\" > '" + control + "'\nread go < '" + release + "'\n" + INTERRUPTED_RESULT
                + "read line\n" + assistant("second") + RESULT);
        CliProcess process = claude(cli);
        TurnRecorder turn = new TurnRecorder();
        List<String> answers = new CopyOnWriteArrayList<>();
        suspendOnACall(process, delays, turn, "ask_person", "{\"question\":\"which?\"}", answers);

        process.endTurn(5_000);   // returns without waiting for the CLI
        assertEquals(List.of(CliProcess.TURN_ENDED), answers);
        assertFalse(process.isSuspended());

        // A call the CLI parks while its interrupted turn ends is answered at once, and reaches no prompt.
        List<String> late = new CopyOnWriteArrayList<>();
        process.park("calc", "{}", late::add);
        process.sync();
        assertEquals(List.of(CliProcess.TURN_ENDED), late);

        // The next prompt, sent before the interrupted turn has reached its result, starts after it.
        TurnRecorder next = new TurnRecorder();
        process.sendPrompt("go on", next);
        BlockingJob<Void> reader = process.readerJob();
        Files.writeString(release, "go\n");
        reader.result().get(10, TimeUnit.SECONDS);
        process.deferredStart().result().get(10, TimeUnit.SECONDS);
        process.sync();
        assertTrue(Files.readString(control).contains("\"subtype\":\"interrupt\""), Files.readString(control));
        assertEquals(List.of("second"), next.contents(), "nothing of the interrupted turn reaches the next prompt");
        assertEquals(List.of(0), next.statuses());
        assertEquals(List.of(CliProcess.SUSPENDED), turn.statuses(), "the suspended prompt is not told again");
    }

    @Test
    void aCliThatDoesNotEndItsInterruptedTurnInTimeIsStoppedAndThePromptSentMeanwhileStillStarts(@TempDir Path dir)
            throws Exception {
        Path never = pipe(dir, "never");
        Path cli = script(dir, "fake-claude", "read line\nread ctl\nread go < '" + never + "'\n");
        CliProcess process = claude(cli);
        TurnRecorder turn = new TurnRecorder();
        suspendOnACall(process, delays, turn, "calc", "{}", new CopyOnWriteArrayList<>());
        process.endTurn(5_000);
        TurnRecorder next = new TurnRecorder();
        process.sendPrompt("go on", next);
        BlockingJob<Void> stopped = process.readerJob();

        delays.advance(5_000);
        process.sync();
        stopped.result().handle((v, e) -> null).get(10, TimeUnit.SECONDS);
        process.deferredStart().result().get(10, TimeUnit.SECONDS);
        process.sync();
        assertEquals(List.of(), next.ends, "the prompt sent meanwhile was started, not cancelled with the stopped CLI");
        assertTrue(process.isAlive(), "a new CLI runs the prompt");
        process.cancel();
        process.sync();
        assertEquals(List.of(-1), next.statuses());
    }

    @Test
    void aCallWithNoTurnRunningIsRefused(@TempDir Path dir) throws Exception {
        CliProcess process = claude(script(dir, "fake-claude", "read line\n"));
        List<String> answers = new CopyOnWriteArrayList<>();
        process.park("calc", "{}", answers::add);
        assertEquals(1, answers.size());
        assertTrue(answers.get(0).startsWith("error: no turn"), answers.get(0));
    }

    private static CodexProvider codex(Path dir, Path cli, ManualDelays delays) {
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 18090, "sonnet",
                null, dir.resolve("claude-projects"));
        ConversationMcp mcp = new ConversationMcp("http://127.0.0.1:9/mcp", "project1/chat-01", "k");
        return new CodexProvider(settings, "project1", "01", dir, mcp, cli.toString(), delays);
    }

    private static final ProviderContext CTX = new ProviderContext(null, List.of(), false, () -> {}, body -> {}, true);

    @Test
    void codexParksACallAndGoesOnWithItsResult(@TempDir Path dir) throws Exception {
        Path answer = pipe(dir, "answer");
        Path cli = script(dir, "fake-codex", "cat > /dev/null\n"
                + "read got < '" + answer + "'\n"
                + "echo '{\"type\":\"thread.started\",\"thread_id\":\"t1\"}'\n"
                + "echo \"{\\\"type\\\":\\\"item.completed\\\",\\\"item\\\":{\\\"id\\\":\\\"i1\\\",\\\"type\\\":\\\"agent_message\\\","
                + "\\\"text\\\":\\\"got $got\\\"}}\"\n"
                + "echo '{\"type\":\"turn.completed\"}'\n");
        CodexProvider codex = codex(dir, cli, delays);
        assertTrue(codex.parksToolCalls() && codex.callsToolsByDefinition());
        List<ChatEvent> events = new CopyOnWriteArrayList<>();
        List<Throwable> ended = new CopyOnWriteArrayList<>();
        List<String> answers = new CopyOnWriteArrayList<>();

        codex.sendPromptThen("compute", null, events::add, CTX, ended::add);
        codex.parkToolCall("calc", "{\"expression\":\"23*47\"}", answers::add);
        codex.sync();
        assertTrue(ended.isEmpty(), "the calls made alongside are waited for");
        delays.advance(CliProcess.PARK_SETTLE_MS);
        codex.sync();
        assertEquals(1, ended.size(), "the turn ends parked on the call");
        assertNull(ended.get(0));
        ChatEvent parked = events.stream().filter(e -> "tool_call".equals(e.type())).findFirst().orElseThrow();
        assertEquals("calc", parked.toolName());
        assertTrue(events.stream().noneMatch(e -> "result".equals(e.type())), "the run has not ended: " + events);

        codex.addToolResults(List.of(new LlmProvider.ToolCallResult(parked.toolUseId(), "calc", "1081")));
        assertEquals(List.of("1081"), answers);
        List<Throwable> resumed = new CopyOnWriteArrayList<>();
        codex.sendPromptThen("", null, events::add, CTX, resumed::add);
        Files.writeString(answer, answers.get(0) + "\n");
        codex.stdoutJob().result().get(10, TimeUnit.SECONDS);
        codex.sync();
        assertTrue(events.stream().anyMatch(e -> "delta".equals(e.type()) && "got 1081".equals(e.content())), events.toString());
        assertTrue(events.stream().anyMatch(e -> "result".equals(e.type())));
        assertEquals(1, resumed.size());
        assertEquals("t1", codex.getSessionId());
    }

    /**
     * Codex's output may close before the settle time after its parked call has passed (the MCP request was dropped as the
     * process ended): the turn is still handed the call first, and the run's end goes to the prompt that goes on with it.
     */
    @Test
    void codexWhoseOutputClosesRightAfterAParkedCallHandsTheCallOverFirst(@TempDir Path dir) throws Exception {
        Path release = pipe(dir, "release");
        Path cli = script(dir, "fake-codex", "cat > /dev/null\nread go < '" + release + "'\n");
        CodexProvider codex = codex(dir, cli, delays);
        List<ChatEvent> events = new CopyOnWriteArrayList<>();
        List<Throwable> ended = new CopyOnWriteArrayList<>();
        List<String> answers = new CopyOnWriteArrayList<>();

        codex.sendPromptThen("compute", null, events::add, CTX, ended::add);
        codex.parkToolCall("calc", "{}", answers::add);
        Files.writeString(release, "go\n");
        codex.stdoutJob().result().get(10, TimeUnit.SECONDS);
        codex.sync();
        assertEquals(1, ended.size(), "the turn ends parked on the call, without waiting for the settle time");
        assertTrue(events.stream().anyMatch(e -> "tool_call".equals(e.type())));
        assertTrue(events.stream().noneMatch(e -> "result".equals(e.type())), events.toString());

        ChatEvent parked = events.stream().filter(e -> "tool_call".equals(e.type())).findFirst().orElseThrow();
        codex.addToolResults(List.of(new LlmProvider.ToolCallResult(parked.toolUseId(), "calc", "1081")));
        List<Throwable> resumed = new CopyOnWriteArrayList<>();
        codex.sendPromptThen("", null, events::add, CTX, resumed::add);
        codex.sync();
        assertEquals(1, resumed.size(), "the held end of the output ends the resumed turn");
        assertTrue(events.stream().anyMatch(e -> "result".equals(e.type())));

        // The settle timer armed by the call fires late; it belongs to an ended party and does nothing.
        delays.advance(CliProcess.PARK_SETTLE_MS);
        codex.sync();
        assertEquals(1, ended.size());
        assertEquals(1, resumed.size());
    }

    @Test
    void codexIsHandedTheMcpServerAndTheSystemMessage(@TempDir Path dir) {
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 18090, "sonnet",
                "gpt-5.5", dir.resolve("claude-projects"));
        CodexProvider codex = new CodexProvider(settings, "project1", "01", dir,
                new ConversationMcp("http://127.0.0.1:28030/mcp", "project1/chat-01", "secret-key"));
        codex.setSystemMessage("line \"one\"\nline two");
        List<String> cmd = codex.buildCommand();
        assertTrue(cmd.contains("mcp_servers.chat-ui.url=\"http://127.0.0.1:28030/mcp\""), cmd.toString());
        assertTrue(cmd.contains("mcp_servers.chat-ui.bearer_token_env_var=\"CHAT_UI_MCP_KEY\""), cmd.toString());
        assertTrue(cmd.contains("mcp_servers.chat-ui.http_headers={\"X-Agent-Connector-Scope\"=\"project1/chat-01\"}"),
                cmd.toString());
        assertTrue(cmd.contains("developer_instructions=\"line \\\"one\\\"\\nline two\""), cmd.toString());
        assertFalse(String.join(" ", cmd).contains("secret-key"), "the key is not on the command line");
        assertEquals("secret-key", codex.launch(cmd, null).addedEnv().get("CHAT_UI_MCP_KEY"));
    }

    @Test
    void claudeIsHandedTheMcpServerInAFileOnlyItsUserReads(@TempDir Path dir) throws Exception {
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 18090, "sonnet",
                null, dir.resolve("claude-projects"));
        ClaudeCodeProvider claude = new ClaudeCodeProvider(settings, "project1", "01", dir,
                com.scivicslab.chatui.agent.ToolSet.HARNESS,
                new ConversationMcp("http://127.0.0.1:28030/mcp", "project1/chat-01", "secret-key"));
        assertTrue(claude.parksToolCalls() && claude.callsToolsByDefinition());
        assertFalse(claude.promptPreface().contains("<invoke>"), claude.promptPreface());
        assertFalse(claude.promptPreface().contains("  "), "no runs of spaces inside a sentence: " + claude.promptPreface());
        Path file = settings.sessionFile("project1", "01", "claude").resolveSibling(
                settings.sessionFile("project1", "01", "claude").getFileName() + ".mcp.json");
        org.json.JSONObject server = new org.json.JSONObject(Files.readString(file))
                .getJSONObject("mcpServers").getJSONObject("chat-ui");
        assertEquals("http://127.0.0.1:28030/mcp", server.getString("url"));
        assertEquals("Bearer secret-key", server.getJSONObject("headers").getString("Authorization"));
        assertEquals("project1/chat-01", server.getJSONObject("headers").getString("X-Agent-Connector-Scope"));
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(file)));
    }
}
