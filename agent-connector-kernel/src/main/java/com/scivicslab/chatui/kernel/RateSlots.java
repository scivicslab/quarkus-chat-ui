package com.scivicslab.chatui.kernel;

import com.scivicslab.pojoactor.core.ActorClosedException;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Spaces calls at least a fixed interval apart. The owner actor holds the next time a call may start. A caller sends it one
 * message and gets back the future that message's later tick completes: the owner reserves the slot and sends itself a timer
 * message ({@link StateOwner#tellAfter}, POJO-actor's scheduler) for the moment the slot is due, and that message completes
 * the caller's future. The owner never waits, so a slot due later holds back nothing, and the callers are let go in the order
 * they asked, one interval apart. Nothing sleeps, loops or starts a thread.
 *
 * <p>The first slot is due at once. Each later slot is due one interval after the one before it.</p>
 */
public final class RateSlots implements AutoCloseable {

    /** The plain state the owner runs. */
    static final class Book {
        private final long intervalMillis;
        private long nextFree;
        /** The callers waiting for a slot, by the timer that lets each go. */
        private final Map<String, CompletableFuture<Void>> waiting = new HashMap<>();
        private StateOwner<Book> self;

        Book(long intervalMillis) {
            this.intervalMillis = intervalMillis;
        }

        /** Reserves the next slot for {@code due}, and lets it go when the slot is due. */
        void reserve(CompletableFuture<Void> due) {
            long now = System.currentTimeMillis();
            long start = Math.max(now, nextFree);
            nextFree = start + intervalMillis;
            if (start <= now) {
                due.complete(null);
                return;
            }
            String[] timer = new String[1];
            timer[0] = self.tellAfter(start - now, b -> b.letGo(timer[0]));
            waiting.put(timer[0], due);
        }

        private void letGo(String timer) {
            CompletableFuture<Void> due = waiting.remove(timer);
            if (due != null) due.complete(null);
        }

        /** Lets every waiting caller go and withdraws their timers. */
        void letAllGo() {
            for (Map.Entry<String, CompletableFuture<Void>> e : waiting.entrySet()) {
                StateOwner.cancelTimer(e.getKey());
                e.getValue().complete(null);
            }
            waiting.clear();
        }
    }

    private final StateOwner<Book> owner;

    /**
     * @param name           the owner's name, for logs
     * @param intervalMillis the least time between the starts of two calls
     */
    public RateSlots(String name, long intervalMillis) {
        Book book = new Book(intervalMillis);
        this.owner = new StateOwner<>(name, book);
        book.self = owner;
    }

    /** Returns when this caller's slot is due; after {@link #close()} it returns at once, unspaced. */
    public void awaitSlot() {
        CompletableFuture<Void> due = new CompletableFuture<>();
        try {
            owner.run(b -> b.reserve(due));
        } catch (ActorClosedException closed) {
            return;   // closed before the message was sent: the call goes ahead, unspaced
        } catch (RuntimeException e) {
            if (!owner.isAlive()) return;
            throw e;
        }
        due.join();
    }

    /** Stops the owner; callers still waiting are let go. */
    @Override
    public void close() {
        try {
            owner.run(Book::letAllGo);
        } catch (RuntimeException e) {
            // already closed: nothing waits
        }
        owner.close();
    }
}
