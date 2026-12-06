package com.scivicslab.chatui.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import com.scivicslab.chatui.kernel.BlockingJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the state the reader, the turn and the tools share promises per way of sending to its owner: an event told by the reader
 * reaches the turn or the autonomous turns by the turn flag as it is when the event arrives (a {@code tell} keeps the order),
 * a turn reading events is ended by {@code cancel()} as an interruption, as the thread interrupt did, and a call parked from
 * another thread is answered through the owner, once.
 */
class CliProcessStateTest {

    private final ManualDelays delays = new ManualDelays();

    private CliProcess process(String binary) {
        return new CliProcess(binary, "K", CliConfig.defaults(null), delays);
    }

    @Test
    void anEventToldWhileNoTurnRunsIsAutonomousAndOneToldDuringATurnIsTheTurns() {
        CliProcess process = process("claude");
        process.routeEvent(StreamEvent.text("assistant", "by itself"));
        process.sync();   // the owner passes the event on to the autonomous pump by a tell of its own
        assertTrue(process.hasAutonomousEvent());
        TurnRecorder drain = new TurnRecorder();
        process.drainAutonomous(drain);
        process.routeEvent(StreamEvent.text("result", null));   // the CLI's own turn ends, so it is not part-way through one
        process.sync();
        assertEquals(List.of("assistant", "result"), drain.types());
        assertEquals(List.of(true), drain.drained);

        process.beginTurn();
        process.routeEvent(StreamEvent.text("assistant", "for the prompt"));
        TurnRecorder turn = new TurnRecorder();
        process.listenToTurn(turn);
        process.sync();
        assertEquals(List.of("for the prompt"), turn.contents());
        assertFalse(process.hasAutonomousEvent());
    }

    @Test
    void theResultEndsTheTurnForTheEventsAfterIt() {
        CliProcess process = process("claude");
        process.beginTurn();
        process.routeEvent(StreamEvent.text("result", null));
        assertFalse(process.isTurnActive(), "the result is the turn boundary");
        process.routeEvent(StreamEvent.text("assistant", "after"));
        process.sync();
        assertTrue(process.hasAutonomousEvent());
    }

    @Test
    void aParkedCallFromAnotherThreadIsAnsweredThroughTheOwnerOnce() throws Exception {
        CliProcess process = process("claude");
        process.beginTurn();
        TurnRecorder turn = new TurnRecorder();
        process.listenToTurn(turn);
        List<String> answers = new CopyOnWriteArrayList<>();
        BlockingJob.start("test-park", () -> {
            process.park("calc", "{}", answers::add);
            return null;
        }, null).result().get(5, TimeUnit.SECONDS);
        process.sync();
        assertEquals(List.of(StreamEvent.PARKED_CALL), turn.types());
        assertTrue(answers.isEmpty(), "the call waits until the conversation has answered it");

        // No other call came within the settle time: the turn is parked on the call.
        delays.advance(CliProcess.PARK_SETTLE_MS);
        process.sync();
        assertEquals(List.of(CliProcess.SUSPENDED), turn.statuses());
        assertTrue(process.isSuspended());

        String id = turn.events.get(0).toolUseId();
        process.answer(id, "42");
        assertEquals(List.of("42"), answers);
        process.answer(id, "43");   // a second answer finds no waiter
        assertEquals(List.of("42"), answers, "the waiter was told once");
    }

    @Test
    void aCallParkedWhenNoTurnRunsIsAnsweredAtOnceWithAnError() {
        CliProcess process = process("claude");
        List<String> answers = new CopyOnWriteArrayList<>();
        process.park("calc", "{}", answers::add);
        assertEquals(1, answers.size());
        assertTrue(answers.get(0).startsWith("error: no turn"), answers.get(0));
    }

    @Test
    void cancelEndsATurnReadingEventsAsAnInterruption(@TempDir Path dir) throws Exception {
        Path script = dir.resolve("fake-claude");
        Files.writeString(script, "#!/bin/bash\nread line\nsleep 60\n");
        assertTrue(script.toFile().setExecutable(true));
        CliProcess process = process(script.toString());
        TurnRecorder turn = new TurnRecorder();
        process.sendPrompt("hello", turn);   // returns once written; the turn waits for the CLI's first event
        process.sync();
        assertEquals(List.of(), turn.ends);
        process.cancel();
        process.sync();
        assertEquals(List.of(-1), turn.statuses(), "an interrupted turn ends with -1");
        assertEquals(null, turn.ends.get(0).failure());
        assertFalse(process.isAlive());

        process.beginTurn();
        TurnRecorder next = new TurnRecorder();
        process.listenToTurn(next);
        process.sync();
        assertEquals(List.of(), next.events, "nothing is left for the next turn");
        assertEquals(List.of(), next.ends, "the next turn is not ended by the earlier cancel");
    }

    /**
     * A cancel that arrives while the process and its reader job are being started is not lost, and breaks nothing: over 200
     * rounds with the cancel sent from another job as the start begins, the prompt ends once as interrupted (cancelled, or
     * failed because its process was stopped) and no process is left running.
     */
    @Test
    void aCancelWhileTheProcessAndItsReaderStartAreNotLost(@TempDir Path dir) throws Exception {
        Path script = dir.resolve("fake-claude");
        Files.writeString(script, "#!/bin/bash\nread line\nsleep 30\n");
        assertTrue(script.toFile().setExecutable(true));
        for (int round = 0; round < 200; round++) {
            CliProcess process = process(script.toString());
            List<BlockingJob<Void>> canceller = new CopyOnWriteArrayList<>();
            process.startBegan = () -> canceller.add(BlockingJob.start("test-cancel", () -> {
                process.cancel();
                return null;
            }, null));
            TurnRecorder turn = new TurnRecorder();
            process.sendPrompt("hello", turn);
            canceller.get(0).result().get(15, TimeUnit.SECONDS);
            process.sync();
            assertEquals(List.of(-1), turn.statuses(), "round " + round + ": " + turn.ends);
            assertFalse(process.isAlive(), "round " + round + ": the cancel was lost, the process still runs");
        }
    }

    /** A setter on one thread and the turn's own update of the session id on another do not overwrite each other. */
    @Test
    void twoThreadsUpdatingTheOptionsLoseNeitherUpdate() throws Exception {
        for (int round = 0; round < 200; round++) {
            CliProcess process = process("claude");
            BlockingJob<Void> a = BlockingJob.start("test-a", () -> {
                process.updateConfig(c -> c.withModel("m"));
                return null;
            }, null);
            BlockingJob<Void> b = BlockingJob.start("test-b", () -> {
                process.updateConfig(c -> c.withSessionId("s"));
                return null;
            }, null);
            a.result().get(5, TimeUnit.SECONDS);
            b.result().get(5, TimeUnit.SECONDS);
            assertEquals("m", process.getConfig().model(), "round " + round);
            assertEquals("s", process.getConfig().sessionId(), "round " + round);
        }
    }
}
