package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.kernel.BlockingJob;
import com.scivicslab.chatui.kernel.StateOwner;
import com.scivicslab.pojoactor.core.ActorClosedException;
import com.scivicslab.pojoactor.core.ActorRef;

import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Who hears that a request's turn has ended, and how: the continuation of an {@code ask_chat} request, a queued prompt or a
 * request a conversation received. It replaces the future that used to be passed down the queue and completed by the
 * conversation's thread; nobody waits on it. The party that wants the answer is held as an {@link ActorRef} and is told the
 * answer with {@code tell} ({@link #to}), or, for a delivery that blocks, a job of its own is started ({@link #onJob}).
 *
 * <p>{@link #ended} runs the continuation once: a second call (a withdrawal after the answer, say) does nothing, as a second
 * {@code complete} of a future did nothing. {@link #isEnded()} is the status that {@code CompletableFuture.isDone()} was used
 * for. Once-ness is kept by a small actor that owns the one flag; it is closed when the end happens, and a closed flag actor
 * is how {@code isEnded} knows.</p>
 */
public final class TurnEnd {

    private static final Logger LOG = Logger.getLogger(TurnEnd.class.getName());

    /** What the flag actor owns. */
    private static final class Flag {
        private boolean fired;

        /** @return true for the first call only */
        boolean fire() {
            if (fired) return false;
            fired = true;
            return true;
        }
    }

    private static final TurnEnd NOBODY = new TurnEnd(r -> { }, null);

    private final Consumer<TurnReply> then;
    /** Owns the once-flag; {@code null} for an end that is not tracked. */
    private final StateOwner<Flag> flag;

    private TurnEnd(Consumer<TurnReply> then, StateOwner<Flag> flag) {
        this.then = then;
        this.flag = flag;
    }

    private static TurnEnd tracking(Consumer<TurnReply> then) {
        return new TurnEnd(then, new StateOwner<>("turn-end", new Flag()));
    }

    /**
     * @return an end nobody listens to and nobody asks about, shared; for a prompt typed on the screen, or one that
     *         sent no request, where the queue demands an end but no one hears it
     */
    public static TurnEnd nobody() {
        return NOBODY;
    }

    /** @return an end nobody listens to, whose {@link #isEnded()} says whether it was told (a request sent to another instance) */
    public static TurnEnd tracked() {
        return tracking(r -> { });
    }

    /** @return an end that has already happened, for a request answered before a restart */
    public static TurnEnd alreadyEnded() {
        TurnEnd end = tracked();
        end.ended(TurnReply.NONE);
        return end;
    }

    /**
     * @param who  the actor that wants the answer
     * @param next what it does with the answer, as one of its own messages
     */
    public static <W> TurnEnd to(ActorRef<W> who, BiConsumer<W, TurnReply> next) {
        return tracking(reply -> who.tell(w -> next.accept(w, reply)).exceptionally(e -> null));
    }

    /**
     * A delivery that blocks (it asks another conversation's queue, or calls another instance) must not run in the
     * conversation's actor that ends the turn, so it runs as a job of its own. What it throws is logged.
     */
    public static TurnEnd onJob(String name, Consumer<TurnReply> delivery) {
        return tracking(reply -> BlockingJob.start(name, () -> {
            try {
                delivery.accept(reply);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "a reply could not be delivered", e);
            }
            return null;
        }, null));
    }

    /** Tells whoever waits that the turn ended with {@code reply}. Only the first call does. */
    public void ended(TurnReply reply) {
        if (flag == null) return;
        boolean first;
        try {
            first = flag.ask(Flag::fire);
        } catch (ActorClosedException alreadyEnded) {
            return;
        }
        flag.close();
        if (first) then.accept(reply);
    }

    /** @return whether the turn has ended (or the request was withdrawn), as far as this end was told */
    public boolean isEnded() {
        if (flag == null) return false;
        try {
            return flag.ask(f -> f.fired);
        } catch (ActorClosedException alreadyEnded) {
            return true;
        }
    }
}
