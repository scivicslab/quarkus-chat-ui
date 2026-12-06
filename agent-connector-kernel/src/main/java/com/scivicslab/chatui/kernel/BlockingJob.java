package com.scivicslab.chatui.kernel;

import com.scivicslab.pojoactor.core.ActorRef;

import java.util.concurrent.CompletableFuture;

/**
 * One blocking piece of work (reading a process's stream, one HTTP call, one model call) run by an
 * actor that owns it: the owner starts it, can cancel it, and reports its end through {@link #result()}.
 *
 * <p>The work runs as one message of its own actor, so on that actor's virtual thread, not on a real
 * thread and not on a thread this code starts itself. A blocked read there costs a virtual thread, which
 * is what a blocking read is for; CPU-heavy work does not belong in a job. The actor is created for the
 * job and closes itself as the work's message ends, however it ends, so a job leaves nothing running.</p>
 *
 * <p>{@link #cancel()} is sent with {@code tellNow}: the actor's one message is the work itself, still
 * running, so a message sent through its mailbox would wait behind the very work it means to stop. The
 * cancel action ends the work from outside, and for a read of a process's pipe that means destroying the
 * process: closing the pipe's stream does not wake a read that is blocked in it (measured with {@code cat}),
 * and neither does an interrupt. The work then returns or throws and the job ends.</p>
 *
 * @param <R> what the work returns
 */
public final class BlockingJob<R> {

    /**
     * The work of a job.
     *
     * @param <R> what it returns
     */
    @FunctionalInterface
    public interface Body<R> {
        /**
         * @return the work's value
         * @throws Exception whatever ends the work abnormally; it becomes the failure of {@link BlockingJob#result()}
         */
        R run() throws Exception;
    }

    /** The plain object the actor wraps: the work, and what ends it from outside. */
    private static final class Work<R> {
        private final Body<R> body;
        private final Runnable canceller;

        Work(Body<R> body, Runnable canceller) {
            this.body = body;
            this.canceller = canceller;
        }

        /** Runs the work; what it throws leaves as it is, so the job's future fails with the work's own exception. */
        R run() {
            try {
                return body.run();
            } catch (Exception e) {
                throw BlockingJob.<RuntimeException>rethrow(e);
            }
        }

        void cancel() {
            if (canceller != null) canceller.run();
        }
    }

    private final ActorRef<Work<R>> owner;
    private final CompletableFuture<R> result;

    private BlockingJob(String name, Body<R> body, Runnable canceller) {
        this.owner = new ActorRef<>(name, new Work<>(body, canceller));
        // The future is the one the owner's own ask returns: it completes with the work's value, or fails with what the
        // work threw. The work's message closes its own actor as its last act (close() called from the actor's own turn
        // does not wait for itself), so no continuation is attached to the future.
        this.result = owner.ask(w -> {
            try {
                return w.run();
            } finally {
                owner.close();
            }
        });
    }

    /**
     * Starts {@code body} on a new actor.
     *
     * @param name      the actor's name, for logs
     * @param body      the blocking work
     * @param canceller what {@link #cancel()} does to end the work from outside, or {@code null} for none
     * @param <R>       what the work returns
     * @return the running job
     */
    public static <R> BlockingJob<R> start(String name, Body<R> body, Runnable canceller) {
        return new BlockingJob<>(name, body, canceller);
    }

    /**
     * @return the future of the work's value; it fails with what the work threw, and completes as the work's
     *         message ends, so a caller that waits on it sees the end of the work
     */
    public CompletableFuture<R> result() {
        return result;
    }

    /**
     * Ends the running work from outside, without waiting for it; the job then ends as it ends. A job that
     * has already ended ignores this.
     */
    public void cancel() {
        if (result.isDone()) return;
        owner.tellNow(Work::cancel).exceptionally(failure -> null);
    }

    /** @return whether the job's actor still runs; false once the work has ended */
    boolean ownerAlive() {
        return owner.isAlive();
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> T rethrow(Throwable t) throws T {
        throw (T) t;
    }
}
