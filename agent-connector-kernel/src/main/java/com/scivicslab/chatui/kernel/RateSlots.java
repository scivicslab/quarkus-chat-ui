package com.scivicslab.chatui.kernel;

import com.scivicslab.pojoactor.core.ActorClosedException;
import com.scivicslab.pojoactor.core.ActorRef;

import java.util.concurrent.CompletionException;

/**
 * Spaces calls at least a fixed interval apart. The owner actor holds the next time a call may start; a caller sends it one
 * message, {@link #awaitSlot()}, and the answer to that message is the permission to start. The owner handles one message at a
 * time, so the callers are let go in the order they asked, one interval apart, with no flag, lock or future of this class's
 * own: the only wait is the join of the future the caller's own {@code ask} returned.
 *
 * <p>The first slot is due at once. Each later slot is due one interval after the one before it. The owner waits out the
 * interval on its own virtual thread, inside the message that grants the slot, and does no other work, so a wait there
 * holds back nothing but the next slot.</p>
 */
public final class RateSlots implements AutoCloseable {

    /** The plain state the owner runs. */
    static final class Book {
        private final long intervalMillis;
        private long nextFree;

        Book(long intervalMillis) {
            this.intervalMillis = intervalMillis;
        }

        /** Holds this message until the slot is due, then reserves the one after it. */
        void pass() throws InterruptedException {
            long now = System.currentTimeMillis();
            long start = Math.max(now, nextFree);
            nextFree = start + intervalMillis;
            if (start > now) Thread.sleep(start - now);
        }
    }

    private final ActorRef<Book> owner;

    /**
     * @param name           the owner's name, for logs
     * @param intervalMillis the least time between the starts of two calls
     */
    public RateSlots(String name, long intervalMillis) {
        this.owner = new ActorRef<>(name, new Book(intervalMillis));
    }

    /** Returns when this caller's slot is due; after {@link #close()} it returns at once, unspaced. */
    public void awaitSlot() {
        try {
            owner.ask(b -> {
                try {
                    b.pass();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }).join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof ActorClosedException) return;   // closed: the call goes ahead, unspaced
            throw e;
        } catch (ActorClosedException closed) {
            // closed before the message was sent: the call goes ahead, unspaced
        }
    }

    /** Stops the owner; callers still waiting are let go. */
    @Override
    public void close() {
        owner.close();
    }
}
