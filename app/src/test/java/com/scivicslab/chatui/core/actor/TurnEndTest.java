package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.core.ActorRef;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the {@code done} future of a turn guaranteed, now that it is a {@link TurnEnd} that tells an actor. */
class TurnEndTest {

    /** The answer arrives at the actor that waits, once, and not before the turn ended. */
    @Test
    void theAnswerIsToldToTheWaitingActorOnce() throws Exception {
        TurnProbe probe = new TurnProbe();
        assertFalse(probe.end().isEnded());
        assertFalse(probe.isDone());
        TurnReply answer = new TurnReply("yes", null, "t1");
        probe.end().ended(answer);
        probe.end().ended(new TurnReply("second", null, "t2"));
        assertSame(answer, probe.get(5, TimeUnit.SECONDS));
        assertTrue(probe.end().isEnded());
        Thread.sleep(50);
        assertSame(answer, probe.peek(), "a second end does not replace the first");
    }

    /** A withdrawal after the answer (or the answer after a withdrawal) tells nothing a second time. */
    @Test
    void aWithdrawalAfterTheAnswerIsNotDelivered() throws Exception {
        List<TurnReply> seen = new ArrayList<>();
        ActorRef<List<TurnReply>> who = new ActorRef<>("seen", seen);
        TurnEnd end = TurnEnd.to(who, List::add);
        TurnReply withdrawn = TurnReply.WITHDRAWN;
        end.ended(withdrawn);
        end.ended(new TurnReply("late", null, null));
        assertEquals(List.of(withdrawn), who.ask(l -> List.copyOf(l)).get(5, TimeUnit.SECONDS));
    }

    /** A delivery that blocks runs as a job of its own, on a virtual thread, not on the thread that ends the turn. */
    @Test
    void theDeliveryRunsOnAJobNotOnTheEndingThread() throws Exception {
        List<Thread> ranOn = new ArrayList<>();
        ActorRef<List<Thread>> where = new ActorRef<>("where", ranOn);
        TurnReply answer = new TurnReply("yes", null, "t1");
        TurnEnd end = TurnEnd.onJob("test-delivery", reply -> where.tell(l -> l.add(Thread.currentThread())));
        end.ended(answer);
        Thread worker = null;
        for (int i = 0; i < 500 && worker == null; i++) {
            List<Thread> now = where.ask(l -> List.copyOf(l)).get(5, TimeUnit.SECONDS);
            if (!now.isEmpty()) worker = now.get(0);
            else Thread.sleep(10);
        }
        assertTrue(worker != null, "the delivery ran");
        assertNotSame(Thread.currentThread(), worker);
        assertTrue(worker.isVirtual());
    }

    /** A delivery that throws does not break the one that ended the turn, and the end counts as ended. */
    @Test
    void aDeliveryThatThrowsDoesNotBreakTheEnder() {
        TurnEnd end = TurnEnd.onJob("test-delivery", reply -> {
            throw new IllegalStateException("queue gone");
        });
        end.ended(TurnReply.NONE);
        assertTrue(end.isEnded());
    }

    /** An end that was told before a restart does not run anything again. */
    @Test
    void anEndThatAlreadyHappenedIsEnded() {
        assertTrue(TurnEnd.alreadyEnded().isEnded());
        assertFalse(TurnEnd.tracked().isEnded());
        TurnEnd.nobody().ended(TurnReply.NONE);
        assertFalse(TurnEnd.nobody().isEnded());
    }
}
