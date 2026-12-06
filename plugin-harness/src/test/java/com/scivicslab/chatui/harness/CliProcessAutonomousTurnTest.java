package com.scivicslab.chatui.harness;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A prompt written while the CLI is part-way through a turn it started by itself (a background job
 * finished and the CLI began answering the notification) must receive its own answer. The CLI
 * answers the two in order and ends each with a {@code result}; the first {@code result} used to
 * end the prompt, so the prompt was answered with the notification's reply and its own answer
 * arrived one turn late, as if nobody had asked for it.
 */
class CliProcessAutonomousTurnTest {

    private final ManualDelays delays = new ManualDelays();

    private CliProcess process() {
        return new CliProcess("claude", "ANTHROPIC_API_KEY", null, delays);
    }

    @Test
    void promptWrittenDuringAnAutonomousTurn_isAnsweredByItsOwnTurn() {
        CliProcess process = process();

        process.routeEvent(StreamEvent.text("assistant", "reply to the notification, first half"));
        process.beginTurn();
        process.routeEvent(StreamEvent.text("assistant", "reply to the notification, second half"));
        process.routeEvent(StreamEvent.result("s1", 0, 0));
        process.routeEvent(StreamEvent.text("assistant", "answer to the prompt"));
        process.routeEvent(StreamEvent.result("s1", 0, 0));
        TurnRecorder turn = new TurnRecorder();
        process.listenToTurn(turn);
        process.sync();

        assertEquals(List.of("answer to the prompt"), turn.contents());
        assertEquals(List.of(0), turn.statuses(), "the prompt's own result ends it");
    }

    @Test
    void theAutonomousTurnsRemainingEvents_stayAvailableToTheIdleMonitor() {
        CliProcess process = process();

        process.routeEvent(StreamEvent.text("assistant", "reply to the notification, first half"));
        process.beginTurn();
        process.routeEvent(StreamEvent.text("assistant", "reply to the notification, second half"));
        process.routeEvent(StreamEvent.result("s1", 0, 0));
        process.sync();

        TurnRecorder drain = new TurnRecorder();
        process.drainAutonomous(drain);
        process.sync();
        assertEquals(List.of("assistant", "assistant", "result"), drain.types());
        assertEquals(List.of(true), drain.drained, "the drain ends at the autonomous turn's result");
        assertFalse(process.hasAutonomousEvent());
    }

    @Test
    void promptWrittenWhileIdle_isStillAnsweredByItsOwnTurn() {
        CliProcess process = process();

        process.routeEvent(StreamEvent.text("assistant", "reply to a finished notification"));
        process.routeEvent(StreamEvent.result("s1", 0, 0));
        process.beginTurn();
        process.routeEvent(StreamEvent.text("assistant", "answer to the prompt"));
        process.routeEvent(StreamEvent.result("s1", 0, 0));
        TurnRecorder turn = new TurnRecorder();
        process.listenToTurn(turn);
        process.sync();

        assertEquals(List.of("answer to the prompt"), turn.contents());
    }

    @Test
    void aDrainWithNothingBufferedEndsAtOnceWithNothingSurfaced() {
        CliProcess process = process();
        TurnRecorder drain = new TurnRecorder();
        process.drainAutonomous(drain);
        process.sync();
        assertEquals(List.of(false), drain.drained);
    }

    @Test
    void aDrainEndsWhenTheCliHasBeenQuietForTheQuietTime() {
        CliProcess process = process();
        process.routeEvent(StreamEvent.text("assistant", "a job finished"));
        process.sync();
        TurnRecorder drain = new TurnRecorder();
        process.drainAutonomous(drain);
        process.sync();
        delays.advance(CliProcess.AUTONOMOUS_QUIET_MS - 1);
        process.sync();
        assertEquals(List.of(), drain.drained, "the turn may still go on");
        delays.advance(1);
        process.sync();
        assertEquals(List.of("a job finished"), drain.contents());
        assertEquals(List.of(true), drain.drained);
    }
}
