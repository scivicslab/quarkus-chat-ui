package com.scivicslab.chatui.kernel;

import com.scivicslab.chatui.core.provider.CancelScope;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ManagedThreadPool;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Runs the calls of one response at the same time and hands the outcomes back in call order. Each call is {@code ask(call, pool)} on an
 * actor of its own, and the caller joins the futures those asks return, on the spot. A cancel is a message to a small actor
 * that owns the futures started so far and cancels them. No thread, latch or future of this class's own is made.
 *
 * <p>Two limits keep it from loading the machine. At most {@link #PER_RESPONSE} calls of one response run at once; the
 * others wait, and an actor is made for a call only when its turn comes. And at most {@link #GLOBAL} calls run at once in
 * the whole process, whichever conversation they belong to: the calls run on one {@link ManagedThreadPool} of that size.</p>
 *
 * <p>A cancelled turn ({@link CancelScope}) cancels the started calls' futures and starts no further call. A call that
 * was not started, or was still running, is a cancelled outcome; a running call that still ends later gives its pool thread
 * back as it ends, and a call still waiting for a pool thread is dropped with its cancelled future. No flag of this class is shared between threads.</p>
 */
public final class ParallelCalls {

    /** How many calls of one response run at once. */
    public static final int PER_RESPONSE = 8;
    /** How many calls run at once in the whole process. */
    public static final int GLOBAL = 8;

    private static final ManagedThreadPool POOL = new ManagedThreadPool(GLOBAL);

    /** One call. */
    @FunctionalInterface
    public interface Call<R> {
        /** @return the call's value */
        R run() throws Exception;
    }

    /**
     * How one call ended.
     *
     * @param value     what it returned, when it ended normally
     * @param failure   what it threw, when it did
     * @param cancelled whether the turn was cancelled before it ended (or before it began)
     */
    public record Outcome<R>(R value, Throwable failure, boolean cancelled) {}

    private ParallelCalls() {
    }

    /** @return the outcomes of {@code calls}, in call order, run under the default limits */
    public static <R> List<Outcome<R>> run(List<Call<R>> calls, CancelScope scope) {
        return run(calls, PER_RESPONSE, POOL, scope);
    }

    /**
     * What the cancel path of one response owns: the futures of the calls started so far, and whether the turn was
     * cancelled. Only its own actor's messages touch it, so the thread that waits and the thread that cancels share no flag.
     */
    private static final class Launched {
        private final List<CompletableFuture<?>> futures = new ArrayList<>();
        private boolean cancelled;

        /** Takes a started call; a call started after the cancel is cancelled at once. */
        void add(CompletableFuture<?> call) {
            if (cancelled) call.cancel(true);
            else futures.add(call);
        }

        /** The turn was cancelled: every call that has not ended becomes a cancelled outcome. */
        void cancelAll() {
            cancelled = true;
            for (CompletableFuture<?> f : futures) f.cancel(true);
        }

        boolean cancelled() {
            return cancelled;
        }
    }

    /**
     * @param calls       the calls, in call order
     * @param perResponse how many of them run at once
     * @param pool        the pool the calls run on; its size is the count of calls that may run at once in the whole process
     * @param scope       the turn's cancel scope
     * @return the outcomes, in call order
     */
    static <R> List<Outcome<R>> run(List<Call<R>> calls, int perResponse, ManagedThreadPool pool, CancelScope scope) {
        int n = calls.size();
        if (n == 0) return new ArrayList<>();
        ActorRef<Launched> launched = new ActorRef<>("parallel-calls", new Launched());
        CancelScope.Registration registration = scope.register(() -> launched.tell(Launched::cancelAll).exceptionally(e -> null));
        if (registration == null) {
            launched.close();
            return allCancelled(n);
        }
        try {
            // Each call is one ask(call, pool) on an actor of its own: its future is the one that ask returns, and the
            // caller joins it on the spot. The pool bounds the calls of the whole process; the loop bounds one response.
            List<CompletableFuture<R>> futures = new ArrayList<>(n);
            List<CompletableFuture<R>> running = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                while (running.size() >= perResponse) {
                    CompletableFuture.anyOf(running.toArray(new CompletableFuture[0])).handle((v, e) -> null).join();
                    running.removeIf(CompletableFuture::isDone);
                }
                if (launched.ask(Launched::cancelled).join()) break;
                ActorRef<Call<R>> actor = new ActorRef<>("parallel-tool-call", calls.get(i));
                CompletableFuture<R> started = actor.ask(ParallelCalls::runCall, pool);
                // close() waits for the call's pool action to end. A cancelled call may still be running, so its actor is
                // closed by a message of its own, which the mailbox takes when the action has ended; closing here would
                // hold the cancel path (the Launched actor's message that cancelled it) for as long as the call runs.
                started.whenComplete((v, e) -> {
                    if (e instanceof CancellationException) actor.tell(a -> actor.close());
                    else actor.close();
                });
                launched.ask(l -> { l.add(started); return null; }).join();
                futures.add(started);
                running.add(started);
            }
            List<Outcome<R>> outcomes = new ArrayList<>(n);
            for (CompletableFuture<R> f : futures) outcomes.add(outcomeOf(f));
            while (outcomes.size() < n) outcomes.add(new Outcome<>(null, null, true));
            return outcomes;
        } finally {
            registration.close();
            launched.close();
        }
    }

    private static <R> R runCall(Call<R> call) {
        try {
            return call.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new CompletionException(e);
        }
    }

    private static <R> Outcome<R> outcomeOf(CompletableFuture<R> ended) {
        try {
            return new Outcome<>(ended.join(), null, false);
        } catch (CancellationException e) {
            return new Outcome<>(null, null, true);
        } catch (CompletionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return new Outcome<>(null, cause, false);
        }
    }

    private static <R> List<Outcome<R>> allCancelled(int n) {
        List<Outcome<R>> outcomes = new ArrayList<>(n);
        for (int i = 0; i < n; i++) outcomes.add(new Outcome<>(null, null, true));
        return outcomes;
    }
}
