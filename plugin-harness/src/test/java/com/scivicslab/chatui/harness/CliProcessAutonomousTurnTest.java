package com.scivicslab.chatui.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A prompt written while the CLI is part-way through a turn it started by itself (a background job
 * finished and the CLI began answering the notification) must receive its own answer. The CLI
 * answers the two in order and ends each with a {@code result}; the first {@code result} used to
 * end the prompt, so the prompt was answered with the notification's reply and its own answer
 * arrived one turn late, as if nobody had asked for it.
 */
class CliProcessAutonomousTurnTest {

    private static List<String> contentsUpToFirstResult(CliProcess process) throws InterruptedException {
        List<String> contents = new ArrayList<>();
        StreamEvent event;
        while ((event = process.pollTurnEvent(100)) != null) {
            if ("result".equals(event.type())) break;
            contents.add(event.content());
        }
        return contents;
    }

    @Test
    void promptWrittenDuringAnAutonomousTurn_isAnsweredByItsOwnTurn() throws Exception {
        CliProcess process = new CliProcess("claude", "ANTHROPIC_API_KEY", null);

        process.routeEvent(StreamEvent.text("assistant", "reply to the notification, first half"));
        process.beginTurn();
        process.routeEvent(StreamEvent.text("assistant", "reply to the notification, second half"));
        process.routeEvent(StreamEvent.result("s1", 0, 0));
        process.routeEvent(StreamEvent.text("assistant", "answer to the prompt"));
        process.routeEvent(StreamEvent.result("s1", 0, 0));

        assertEquals(List.of("answer to the prompt"), contentsUpToFirstResult(process));
    }

    @Test
    void theAutonomousTurnsRemainingEvents_stayAvailableToTheIdleMonitor() throws Exception {
        CliProcess process = new CliProcess("claude", "ANTHROPIC_API_KEY", null);

        process.routeEvent(StreamEvent.text("assistant", "reply to the notification, first half"));
        process.beginTurn();
        process.routeEvent(StreamEvent.text("assistant", "reply to the notification, second half"));
        process.routeEvent(StreamEvent.result("s1", 0, 0));

        List<String> autonomous = new ArrayList<>();
        StreamEvent event;
        while ((event = process.pollAutonomousEvent(0)) != null) autonomous.add(event.type());
        assertEquals(List.of("assistant", "assistant", "result"), autonomous);
    }

    @Test
    void promptWrittenWhileIdle_isStillAnsweredByItsOwnTurn() throws Exception {
        CliProcess process = new CliProcess("claude", "ANTHROPIC_API_KEY", null);

        process.routeEvent(StreamEvent.text("assistant", "reply to a finished notification"));
        process.routeEvent(StreamEvent.result("s1", 0, 0));
        process.beginTurn();
        process.routeEvent(StreamEvent.text("assistant", "answer to the prompt"));
        process.routeEvent(StreamEvent.result("s1", 0, 0));

        assertEquals(List.of("answer to the prompt"), contentsUpToFirstResult(process));
    }

    /**
     * A fake CLI that answers two prompts and, between them, while no turn runs, writes a
     * {@code commands_changed} notice, as Claude Code does when the skill list changes
     * (NoticeBetweenTurnsSwallowsTheNextAnswer_261211_oo01).
     */
    private static Path fakeCliWithNoticeBetweenTurns(Path dir) throws Exception {
        Path script = dir.resolve("fake-claude");
        String turn = "read line\n"
                + "echo '{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"s1\",\"model\":\"m\"}'\n"
                + "echo '{\"type\":\"assistant\",\"message\":{\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"ANSWER\"}]}}'\n"
                + "echo '{\"type\":\"result\",\"subtype\":\"success\",\"result\":\"ANSWER\",\"session_id\":\"s1\"}'\n";
        Files.writeString(script, "#!/bin/bash\n"
                + turn.replace("ANSWER", "answer 1")
                + "echo '{\"type\":\"system\",\"subtype\":\"commands_changed\",\"session_id\":\"s1\",\"commands\":[]}'\n"
                + turn.replace("ANSWER", "answer 2")
                + "sleep 60\n");
        assertTrue(script.toFile().setExecutable(true));
        return script;
    }

    @Test
    void noticeWhileIdle_doesNotSwallowTheNextAnswer(@TempDir Path dir) throws Exception {
        CliProcess process = new CliProcess(fakeCliWithNoticeBetweenTurns(dir).toString(), "UNUSED_KEY",
                CliConfig.defaults(null));
        try {
            assertEquals(0, process.sendPrompt("prompt 1", event -> { }));
            long deadline = System.currentTimeMillis() + 10_000;
            while (!process.hasAutonomousEvent() && System.currentTimeMillis() < deadline) Thread.sleep(20);
            assertTrue(process.hasAutonomousEvent(), "the notice between the turns was routed");

            List<String> answers = new CopyOnWriteArrayList<>();
            int ended = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> process.sendPrompt("prompt 2", event -> {
                if ("assistant".equals(event.type())) answers.add(event.content());
            }));

            assertEquals(0, ended);
            assertEquals(List.of("answer 2"), answers);
        } finally {
            process.cancel();
        }
    }

    @Test
    void rateLimitWhileIdle_doesNotSwallowTheNextAnswer() throws Exception {
        CliProcess process = new CliProcess("claude", "ANTHROPIC_API_KEY", null);

        process.routeEvent(new StreamEvent("rate_limit_event", null, null, -1, -1, false, "{}"));
        process.beginTurn();
        process.routeEvent(StreamEvent.text("assistant", "answer to the prompt"));
        process.routeEvent(StreamEvent.result("s1", 0, 0));

        assertEquals(List.of("answer to the prompt"), contentsUpToFirstResult(process));
    }
}
