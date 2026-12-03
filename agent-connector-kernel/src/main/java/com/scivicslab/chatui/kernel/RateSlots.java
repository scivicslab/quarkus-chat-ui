package com.scivicslab.chatui.kernel;

import com.scivicslab.pojoactor.core.ActorClosedException;
import com.scivicslab.pojoactor.core.ActorRef;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Spaces calls at least a fixed interval apart: an owner actor holds the next time a call may start; a caller asks it for
 * a slot, and the owner makes an actor for the slot whose one message waits, on its own virtual thread, until the slot is due.
 * The caller waits on the future that {@code ask} returns; no future is made here.
 *
 * <p>The first slot is due at once. Each later slot is due one interval after the one before it, in the order the callers asked,
 * however many ask together.</p>
 */
public final class RateSlots implements AutoCloseable {

    /** The plain object of one slot's actor: it waits until the slot is due, and the close wakes it. */
    static final class Due {
        private final long delayMillis;
        private volatile Thread waiter;
        private volatile boolean woken;

        Due(long delayMillis) {
            this.delayMillis = delayMillis;
        }

        /** The slot's one message: returns when the slot is due, or when it is woken (closed or abandoned). */
        Void waitUntilDue() {
            waiter = Thread.currentThread();
            try {
                if (!woken) Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                // woken: the call goes ahead
            } finally {
                waiter = null;
                Thread.interrupted();
            }
            return null;
        }

        /** The emergency release ({@code tellNow}): the wait ends at once. */
        void wake() {
            woken = true;
            Thread w = waiter;
            if (w != null) w.interrupt();
        }
    }

    /** The plain state the owner runs. */
    static final class Book {
        private final long intervalMillis;
        private long nextFree;
        private final java.util.Set<ActorRef<Due>> waiting = new java.util.LinkedHashSet<>();

        Book(long intervalMillis) {
            this.intervalMillis = intervalMillis;
        }

        /** Reserves the next slot for a caller that asks at {@code now}, with the actor that waits for it. */
        ActorRef<Due> reserve(long now) {
            long start = Math.max(now, nextFree);
            nextFree = start + intervalMillis;
            ActorRef<Due> due = new ActorRef<>("rate-slot", new Due(start - now));
            waiting.add(due);
            return due;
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

    /**
     * Returns when this caller's slot is due.
     *
     * @throws InterruptedException when the caller is interrupted while it waits
     */
    public void awaitSlot() throws InterruptedException {
        CompletableFuture<Void> due = slot();
        try {
            due.get();
        } catch (InterruptedException e) {
            due.cancel(true);
            throw e;
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof ActorClosedException) return;   // closed: the call goes ahead, unspaced
            throw new IllegalStateException(e.getCause());
        }
    }

    /** @return the future that {@code ask} returns for the slot's wait; the slot is reserved now */
    public CompletableFuture<Void> slot() {
        return owner.ask(b -> b.reserve(System.currentTimeMillis())).thenCompose(due -> {
            CompletableFuture<Void> waited = due.ask(Due::waitUntilDue);
            waited.whenComplete((v, e) -> {
                due.close();
                owner.tell(b -> b.waiting.remove(due)).exceptionally(x -> null);
            });
            return waited;
        });
    }

    /** Stops the owner; a caller still waiting is let go. */
    @Override
    public void close() {
        java.util.List<ActorRef<Due>> let;
        try {
            let = owner.ask(b -> {
                java.util.List<ActorRef<Due>> all = new java.util.ArrayList<>(b.waiting);
                b.waiting.clear();
                return all;
            }).join();
        } catch (CompletionException e) {
            let = java.util.List.of();   // already closed
        }
        owner.close();
        for (ActorRef<Due> due : let) due.tellNow(Due::wake).exceptionally(e -> null);
    }
}
