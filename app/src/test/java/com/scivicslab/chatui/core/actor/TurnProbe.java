package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.core.ActorRef;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Test-side listener of a {@link TurnEnd}: the end tells an actor that holds the answer, and the test looks at that actor.
 * What a test used to read from the {@code done} future it passed in, it reads here.
 */
public final class TurnProbe {

    /** What the probe's actor holds. */
    public static final class Held {
        private TurnReply reply;

        void hold(TurnReply r) {
            if (reply == null) reply = r;
        }
    }

    private final ActorRef<Held> held = new ActorRef<>("turn-probe", new Held());
    private final TurnEnd end = TurnEnd.to(held, Held::hold);

    /** @return the end to pass where a turn's {@code done} goes */
    public TurnEnd end() {
        return end;
    }

    /** @return the answer told so far, or {@code null} */
    public TurnReply peek() {
        return held.ask(h -> h.reply).join();
    }

    public boolean isDone() {
        return peek() != null;
    }

    /** Looks at the actor until it holds the answer. */
    public TurnReply get(long timeout, TimeUnit unit) throws TimeoutException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        TurnReply r;
        while ((r = peek()) == null) {
            if (System.nanoTime() > deadline) throw new TimeoutException("the turn did not end in " + timeout + " " + unit);
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        return r;
    }

    public TurnReply get() throws TimeoutException {
        return get(60, TimeUnit.SECONDS);
    }

    public TurnReply join() {
        try {
            return get();
        } catch (TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }
}
