package com.scivicslab.chatui.kernel;

import com.scivicslab.pojoactor.core.ActorClosedException;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.scheduler.Scheduler;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

/**
 * Spaces calls at least a fixed interval apart, without anyone sleeping: an owner actor holds the next time a call may
 * start; a caller asks it for a slot, and the answer arrives, as a message POJO-actor's scheduler sends, when the slot is due.
 *
 * <p>The first slot is due at once. Each later slot is due one interval after the one before it, in the order the callers asked,
 * however many ask together.</p>
 */
public final class RateSlots implements AutoCloseable {

    /** The plain state the owner runs. */
    static final class Book {
        private final long intervalMillis;
        private long nextFree;
        private long issued;
        /** The slots not yet due, so a close can let their callers go. */
        private final java.util.Set<CompletableFuture<Void>> waiting = new java.util.LinkedHashSet<>();

        Book(long intervalMillis) {
            this.intervalMillis = intervalMillis;
        }

        /** Reserves the next slot for a caller that asks at {@code now}. @return how long until it is due, and its number */
        Slot reserve(long now) {
            long start = Math.max(now, nextFree);
            nextFree = start + intervalMillis;
            return new Slot(start - now, ++issued);
        }
    }

    /** One reserved slot: how long until it is due, and which slot it is. */
    record Slot(long delayMillis, long number) {}

    private final String name;
    private final ActorRef<Book> owner;
    private final Scheduler timer = new Scheduler(1);

    /**
     * @param name           the owner's name, for logs
     * @param intervalMillis the least time between the starts of two calls
     */
    public RateSlots(String name, long intervalMillis) {
        this.name = name;
        this.owner = new ActorRef<>(name, new Book(intervalMillis));
    }

    /**
     * Returns when this caller's slot is due. The caller waits, on its own thread (a virtual thread in this
     * application), for the message that says so; nothing sleeps and no continuation is attached.
     *
     * @throws InterruptedException when the caller is interrupted while it waits
     */
    public void awaitSlot() throws InterruptedException {
        CompletableFuture<Void> due = new CompletableFuture<>();
        try {
            // The slot is reserved, and the caller's wait registered, in one message, so a close cannot miss it.
            Slot slot = owner.ask(b -> {
                Slot s = b.reserve(System.currentTimeMillis());
                if (s.delayMillis() > 0) b.waiting.add(due);
                return s;
            }).get();
            if (slot.delayMillis() <= 0) return;
            // The scheduler's message completes the wait when the slot is due, and takes it off the owner's list.
            timer.scheduleOnce(name + "-slot-" + slot.number(), owner, b -> {
                b.waiting.remove(due);
                due.complete(null);
            }, slot.delayMillis(), TimeUnit.MILLISECONDS);
            due.get();
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof ActorClosedException) return;   // closed: the call goes ahead, unspaced
            throw new IllegalStateException(e.getCause());
        }
    }

    /** Stops the owner and the timer; a caller still waiting is let go. */
    @Override
    public void close() {
        java.util.List<CompletableFuture<Void>> let;
        try {
            let = owner.ask(b -> {
                java.util.List<CompletableFuture<Void>> all = new java.util.ArrayList<>(b.waiting);
                b.waiting.clear();
                return all;
            }).join();
        } catch (CompletionException e) {
            let = java.util.List.of();   // already closed
        }
        timer.close();
        owner.close();
        let.forEach(f -> f.complete(null));
    }
}
