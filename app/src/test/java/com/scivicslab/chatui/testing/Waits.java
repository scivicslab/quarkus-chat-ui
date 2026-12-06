package com.scivicslab.chatui.testing;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;
import com.scivicslab.pojoactor.core.scheduler.Scheduler;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * How the tests wait: a pause or a retry is a message the library's scheduler sends to an actor, and the test joins the future
 * that message completes. Nothing here sleeps, loops or starts a thread. Prefer completing a future from the effect itself (a
 * callback, a message) and joining it with {@link #join}; use {@link #until} only for a state that has no event to wait on.
 */
public final class Waits {

    private static final ActorSystem SYSTEM = new ActorSystem("test-waits", 2);
    /** The scheduler's own threads only enqueue. */
    private static final Scheduler CLOCK = new Scheduler(2);

    private Waits() {}

    /** Returns after {@code ms}. */
    public static void pause(long ms) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        ActorRef<CompletableFuture<Void>> clock = SYSTEM.actorOf("pause-" + UUID.randomUUID(), done);
        String task = CLOCK.scheduleOnce("tick-" + UUID.randomUUID(), clock, f -> f.complete(null), ms, TimeUnit.MILLISECONDS);
        try {
            done.join();
        } finally {
            CLOCK.cancelTask(task);
            clock.close();
        }
    }

    /** Joins {@code future}, failing the test with {@code what} when it does not complete within {@code timeoutMs}. */
    public static <T> T join(CompletableFuture<T> future, long timeoutMs, String what) {
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError("timed out after " + timeoutMs + " ms: " + what);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted: " + what, e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new AssertionError(what + " failed: " + e.getCause(), e.getCause());
        }
    }

    /**
     * Checks {@code condition} now, and again every {@code periodMs} (each check is a message, the next sent from the
     * previous), until it holds or {@code timeoutMs} has passed.
     *
     * @return whether the condition held
     */
    public static boolean until(long periodMs, long timeoutMs, BooleanSupplier condition) {
        Boolean held = answer(periodMs, timeoutMs, () -> condition.getAsBoolean() ? Boolean.TRUE : null);
        return held != null;
    }

    /** {@link #until(long, long, BooleanSupplier)} with a 10 ms period; fails with {@code what} when the time runs out. */
    public static void await(long timeoutMs, String what, BooleanSupplier condition) {
        if (!until(10, timeoutMs, condition)) throw new AssertionError("timed out after " + timeoutMs + " ms: " + what);
    }

    /**
     * Calls {@code probe} now, and again every {@code periodMs} while it answers {@code null}, until it answers something,
     * throws, or {@code timeoutMs} has passed.
     *
     * @return the probe's answer, or {@code null} when the time ran out
     */
    public static <T> T answer(long periodMs, long timeoutMs, Callable<T> probe) {
        CompletableFuture<T> done = new CompletableFuture<>();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        ActorRef<Retry<T>> retry = SYSTEM.actorOf("retry-" + UUID.randomUUID(), new Retry<>(probe, deadline, periodMs, done));
        retry.tell(r -> r.attempt(retry));
        try {
            return done.join();
        } finally {
            retry.close();
        }
    }

    /** One probe being retried; each attempt is a message, and the next is sent from the previous one. */
    private static final class Retry<T> {
        private final Callable<T> probe;
        private final long deadline;
        private final long periodMs;
        private final CompletableFuture<T> done;
        private String pending;

        Retry(Callable<T> probe, long deadline, long periodMs, CompletableFuture<T> done) {
            this.probe = probe;
            this.deadline = deadline;
            this.periodMs = periodMs;
            this.done = done;
        }

        void attempt(ActorRef<Retry<T>> self) {
            try {
                T answer = probe.call();
                if (answer != null) {
                    done.complete(answer);
                } else if (System.nanoTime() - deadline >= 0) {
                    done.complete(null);
                } else {
                    pending = CLOCK.scheduleOnce("retry-" + UUID.randomUUID(), self, r -> r.attempt(self), periodMs,
                            TimeUnit.MILLISECONDS);
                }
            } catch (Exception e) {
                done.completeExceptionally(e);
            }
        }
    }
}
