package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.chatui.kernel.BlockingJob;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A cancel that arrives while a Codex run is being started is not lost (the run is stopped), and an event of an older run
 * never ends a later one.
 */
class CodexCancelWindowTest {

    @Test
    void aCancelWhileTheRunStartsIsNotLost(@TempDir Path dir) throws Exception {
        Path fake = dir.resolve("fake-codex");
        // exec: the process that is stopped is the one that holds stdout; a child left behind by a stopped shell would keep
        // the pipe open and the turn would wait for it to end
        Files.writeString(fake, "#!/bin/sh\ncat >/dev/null\nexec sleep 30\n");
        assertTrue(fake.toFile().setExecutable(true));
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 1, "sonnet", null, dir);
        for (int round = 0; round < 200; round++) {
            CodexProvider provider = new CodexProvider(settings, "project", "chat" + round, dir, List.of(fake.toString()));
            // The turn's start has begun: a cancel sent from another job now comes during it, at whatever point it lands.
            List<BlockingJob<Void>> canceller = new CopyOnWriteArrayList<>();
            provider.startBegan = () -> canceller.add(BlockingJob.start("test-cancel", () -> {
                provider.cancel();
                return null;
            }, null));
            List<ChatEvent> events = new CopyOnWriteArrayList<>();
            List<Throwable> ended = new CopyOnWriteArrayList<>();
            provider.sendPromptThen("hello", null, events::add, ProviderContext.simple(null), ended::add);
            canceller.get(0).result().get(10, TimeUnit.SECONDS);
            BlockingJob<Void> reader = provider.stdoutJob();
            if (reader != null) reader.result().get(15, TimeUnit.SECONDS);   // ends only if the stop reached the process
            provider.sync();
            assertEquals(1, ended.size(), "round " + round + ": the turn ended once");
            assertFalse(provider.processAlive(), "round " + round + ": the process still runs");
            assertTrue(events.stream().noneMatch(e -> "error".equals(e.type())), "round " + round + ": " + events);
        }
    }

    @Test
    void anEventOfAnOlderRunIsDroppedAndOneOfTheCurrentRunIsQueued(@TempDir Path dir) {
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 1, "sonnet", null, dir);
        CodexProvider provider = new CodexProvider(settings, "project", "chat", dir, List.of("unused"));
        CodexProvider.CodexState state = provider.new CodexState();
        state.runId = 2;
        state.offerOfRun(1, StreamEvent.text("output_closed", null));   // a late close of run 1
        state.offerOfRun(2, StreamEvent.text("assistant", "of run 2"));
        List<StreamEvent> seen = new CopyOnWriteArrayList<>();
        provider.attachToRun(new TurnPump.Party() {
            @Override public TurnPump.Step event(StreamEvent event) {
                seen.add(event);
                return TurnPump.Step.GO_ON;
            }

            @Override public void ended(TurnPump.End how) { }
        });
        provider.sync();
        assertEquals(List.of("of run 2"), seen.stream().map(StreamEvent::content).toList(),
                "run 1's close did not reach run 2's party");
        state.appendStderrOfRun(1, "late");
        state.appendStderrOfRun(2, "now");
        assertEquals("now", state.stderr.toString());
    }
}
