package com.scivicslab.chatui.kernel;

import com.scivicslab.pojoactor.core.ActorRef;

import java.util.concurrent.TimeUnit;

/**
 * The waiting party of a synchronous boundary: a plain thread that must return a value (a servlet-style MCP handler, a
 * {@link StateOwner#poll}) and so cannot be handed its answer as a message. The answer is told to an actor ({@link #actor()}),
 * as every other waiter of the system is, and the thread looks at that actor with {@code ask} until it holds an answer.
 *
 * <p>No future is made here and none is completed by another thread: the party that finishes calls
 * {@code waiter.actor().tell(...)} (or {@link Slot#answer} through a stored continuation), and the thread's
 * {@link #await} is a loop of {@code ask}, the only joined futures. This is the one place where a thread sleeps between two
 * looks, because POJO-actor has no way to hand the caller of a synchronous method a future that a later message completes.</p>
 *
 * @param <T> the answer
 */
public final class SyncWaiter<T> implements AutoCloseable {

    /** What the actor holds: the answer, or that the wait was cancelled. */
    public static final class Slot<T> {
        private T answer;
        private boolean answered;
        private boolean cancelled;

        /** Told by the party that finishes: the answer. The first of {@code answer} and {@code cancel} wins. */
        public void answer(T value) {
            if (answered || cancelled) return;
            answer = value;
            answered = true;
        }

        /** Told by the party that ends the wait without an answer. */
        public void cancel() {
            if (answered || cancelled) return;
            cancelled = true;
        }
    }

    /** The first sleep between two looks, and the longest one: an answer waits at most {@code MAX_LOOK_MILLIS} to be seen. */
    private static final long FIRST_LOOK_MILLIS = 1;
    private static final long MAX_LOOK_MILLIS = 20;

    private final ActorRef<Slot<T>> actor;

    public SyncWaiter(String name) {
        this.actor = new ActorRef<>(name, new Slot<>());
    }

    /** @return the actor to tell the answer to */
    public ActorRef<Slot<T>> actor() {
        return actor;
    }

    /**
     * Waits for the answer, at most {@code timeoutMillis}.
     *
     * @param giveUp run when the wait is given up (time out, or the thread interrupted), before the last look: it withdraws the
     *               waiter from whoever would answer it, so that an answer told before the withdrawal is seen by the last look
     * @return the answer, or {@code null} when none arrived in time
     * @throws InterruptedException when the wait was cancelled by {@link Slot#cancel}, or the thread is interrupted and no
     *                              answer had come; an answer that came with the interrupt is returned and the interrupt kept
     */
    public T await(long timeoutMillis, Runnable giveUp) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        long look = FIRST_LOOK_MILLIS;
        try {
            while (true) {
                Slot<T> seen = actor.ask(s -> s.answered || s.cancelled ? s : null).join();
                if (seen != null) return result(seen);
                if (System.nanoTime() - deadline >= 0) break;
                Thread.sleep(look);
                look = Math.min(MAX_LOOK_MILLIS, look * 2);
            }
        } catch (InterruptedException e) {
            giveUp.run();
            Slot<T> last = actor.ask(s -> s).join();   // after every tell sent before the giving up
            if (!last.answered) throw e;
            Thread.currentThread().interrupt();
            return last.answer;
        }
        giveUp.run();
        return result(actor.ask(s -> s).join());
    }

    private static <T> T result(Slot<T> slot) throws InterruptedException {
        if (slot.answered) return slot.answer;
        if (slot.cancelled) throw new InterruptedException("the wait was cancelled");
        return null;
    }

    /** Stops the actor; a party that tells it afterwards is dropped quietly. A pending interrupt of the thread is kept. */
    @Override
    public void close() {
        boolean interrupted = Thread.interrupted();   // closing waits for the actor's thread, and would be cut short
        try {
            actor.close();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
