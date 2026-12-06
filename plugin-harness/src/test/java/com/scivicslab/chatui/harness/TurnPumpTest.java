package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.kernel.StateOwner;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the pump promises the party that runs a turn: the events in the order they happened, those that came while nobody
 * was attached first; the end of the turn at the event the party says is the last; the end of a parked step once the
 * settle time has passed without another event; the event a party holds back kept for the next one; and an idle party
 * asked whether its turn should end. Its timers run on a clock the test moves, so nothing waits for time to pass.
 */
class TurnPumpTest {

    private static final long SETTLE = 300;
    private static final long IDLE = 60_000;

    /** A party that records what it is given and answers each event as {@code step} says. */
    private static final class Recorder implements TurnPump.Party {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<TurnPump.End> ends = new CopyOnWriteArrayList<>();
        final Function<StreamEvent, TurnPump.Step> step;
        boolean settles = true;
        boolean endWhenIdle;
        int idleAsked;

        Recorder(Function<StreamEvent, TurnPump.Step> step) {
            this.step = step;
        }

        Recorder() {
            this(e -> "result".equals(e.type()) ? TurnPump.Step.LAST : TurnPump.Step.GO_ON);
        }

        @Override
        public TurnPump.Step event(StreamEvent event) {
            events.add(event.type() + (event.content() == null ? "" : ":" + event.content()));
            return step.apply(event);
        }

        @Override
        public void ended(TurnPump.End how) {
            ends.add(how);
        }

        @Override
        public boolean idle() {
            idleAsked++;
            return endWhenIdle;
        }

        @Override
        public boolean settles() {
            return settles;
        }
    }

    private final ManualDelays delays = new ManualDelays();
    private final StateOwner<TurnPump> pump = TurnPump.create("test-pump", SETTLE, IDLE, delays);

    private void sync() {
        pump.run(p -> { });
    }

    private void offer(StreamEvent event) {
        pump.tell(p -> p.offer(event));
    }

    private static StreamEvent text(String content) {
        return StreamEvent.text("assistant", content);
    }

    private static StreamEvent parked(String id) {
        return StreamEvent.parkedCall(id, "calc", "{}");
    }

    @Test
    void eventsThatCameWhileNobodyWasAttachedComeFirstInOrder() {
        offer(text("a"));
        offer(text("b"));
        Recorder party = new Recorder();
        pump.tell(p -> p.attach(party));
        offer(text("c"));
        sync();
        assertEquals(List.of("assistant:a", "assistant:b", "assistant:c"), party.events);
        assertTrue(party.ends.isEmpty());
    }

    @Test
    void theLastEventEndsTheTurnAndWhatFollowsWaitsForTheNextParty() {
        Recorder first = new Recorder();
        pump.tell(p -> p.attach(first));
        offer(text("a"));
        offer(StreamEvent.text("result", null));
        offer(text("after"));
        sync();
        assertEquals(List.of("assistant:a", "result"), first.events);
        assertEquals(List.of(TurnPump.End.LAST), first.ends);
        assertTrue(pump.ask(TurnPump::hasBuffered), "the event after the result is kept");

        Recorder second = new Recorder();
        pump.tell(p -> p.attach(second));
        sync();
        assertEquals(List.of("assistant:after"), second.events);
    }

    @Test
    void aParkedCallEndsTheStepOnceTheSettleTimeHasPassedWithoutAnotherEvent() {
        Recorder party = new Recorder();
        pump.tell(p -> p.attach(party));
        offer(parked("c1"));
        sync();
        delays.advance(SETTLE - 1);
        sync();
        assertTrue(party.ends.isEmpty(), "the calls made alongside are still waited for");
        delays.advance(1);
        sync();
        assertEquals(List.of(TurnPump.End.SETTLED), party.ends);
    }

    @Test
    void aCallMadeAlongsideWithinTheSettleTimeStartsItAgain() {
        Recorder party = new Recorder();
        pump.tell(p -> p.attach(party));
        offer(parked("c1"));
        sync();
        delays.advance(200);
        offer(parked("c2"));
        sync();
        delays.advance(100);   // the first call's settle time is over, the second's is not
        sync();
        assertTrue(party.ends.isEmpty(), "the second call's settle time is still running");
        delays.advance(200);
        sync();
        assertEquals(2, party.events.size());
        assertEquals(List.of(TurnPump.End.SETTLED), party.ends, "the step ends once, after the last call");
    }

    @Test
    void aPartyThatDoesNotSettleIsNotEndedByAParkedCall() {
        Recorder party = new Recorder();
        party.settles = false;
        pump.tell(p -> p.attach(party));
        offer(parked("c1"));
        sync();
        assertFalse(delays.pending().contains(SETTLE), "no settle timer is armed");
        delays.advance(SETTLE);
        sync();
        assertTrue(party.ends.isEmpty());
    }

    @Test
    void anEventAPartyHoldsBackIsTheNextPartysFirst() {
        Recorder holding = new Recorder(e -> "output_closed".equals(e.type()) ? TurnPump.Step.HOLD : TurnPump.Step.GO_ON);
        pump.tell(p -> p.attach(holding));
        offer(text("a"));
        offer(StreamEvent.text("output_closed", "0"));
        offer(text("b"));
        sync();
        assertEquals(List.of(TurnPump.End.SETTLED), holding.ends);
        assertEquals(List.of("assistant:a", "output_closed:0"), holding.events);

        Recorder next = new Recorder();
        pump.tell(p -> p.attach(next));
        sync();
        assertEquals(List.of("output_closed:0", "assistant:b"), next.events);
    }

    @Test
    void anIdlePartyIsAskedAndItsTurnGoesOnUntilItSaysItShouldEnd() {
        Recorder party = new Recorder();
        pump.tell(p -> p.attach(party));
        sync();
        delays.advance(IDLE);
        sync();
        assertEquals(1, party.idleAsked);
        assertTrue(party.ends.isEmpty(), "the party said the turn goes on");
        party.endWhenIdle = true;
        delays.advance(IDLE);
        sync();
        assertEquals(2, party.idleAsked);
        assertEquals(List.of(TurnPump.End.IDLE), party.ends);
    }

    @Test
    void anEventResetsTheIdleTime() {
        Recorder party = new Recorder();
        party.endWhenIdle = true;
        pump.tell(p -> p.attach(party));
        sync();
        delays.advance(IDLE / 2);
        offer(text("a"));
        sync();
        delays.advance(IDLE / 2);   // the first timer fires, but the turn was quiet only half the idle time
        sync();
        assertEquals(0, party.idleAsked);
        delays.advance(IDLE / 2);
        sync();
        assertEquals(1, party.idleAsked);
        assertEquals(List.of(TurnPump.End.IDLE), party.ends);
    }

    @Test
    void interruptEndsTheAttachedPartyAndAttachingAnotherInterruptsTheFirst() {
        Recorder first = new Recorder();
        pump.tell(p -> p.attach(first));
        Recorder second = new Recorder();
        pump.tell(p -> p.attach(second));
        pump.tell(TurnPump::interrupt);
        pump.tell(TurnPump::interrupt);   // nobody attached: nothing happens
        sync();
        assertEquals(List.of(TurnPump.End.INTERRUPTED), first.ends);
        assertEquals(List.of(TurnPump.End.INTERRUPTED), second.ends);
        assertFalse(pump.ask(TurnPump::isAttached));
    }

    @Test
    void aTimerOfAnEndedAttachmentDoesNothing() {
        Recorder first = new Recorder();
        pump.tell(p -> p.attach(first));
        offer(parked("c1"));
        offer(StreamEvent.text("result", null));
        Recorder second = new Recorder();
        pump.tell(p -> p.attach(second));
        sync();
        delays.advance(IDLE);
        sync();
        assertEquals(List.of(TurnPump.End.LAST), first.ends);
        assertTrue(second.ends.isEmpty(), "neither the first party's settle timer nor its idle timer ends the second");
        assertEquals(0, first.idleAsked);
    }
}
