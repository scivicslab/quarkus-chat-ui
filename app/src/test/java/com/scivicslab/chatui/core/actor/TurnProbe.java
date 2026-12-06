package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.core.ActorRef;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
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
        /** Completed by the message that holds the answer, so a test joins it instead of looking again and again. */
        private final CompletableFuture<TurnReply> answered = new CompletableFuture<>();

        void hold(TurnReply r) {
            if (reply == null) {
                reply = r;
                answered.complete(r);
            }
        }
    }

    private final Held state = new Held();
    private final ActorRef<Held> held = new ActorRef<>("turn-probe", state);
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

    /** Joins the future the held answer completes. */
    public TurnReply get(long timeout, TimeUnit unit) throws TimeoutException {
        try {
            return state.answered.get(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } catch (TimeoutException e) {
            throw new TimeoutException("the turn did not end in " + timeout + " " + unit);
        }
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
