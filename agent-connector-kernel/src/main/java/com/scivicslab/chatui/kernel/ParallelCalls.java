package com.scivicslab.chatui.kernel;

import com.scivicslab.chatui.core.provider.CancelScope;
import com.scivicslab.pojoactor.core.ActorRef;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Runs the calls of one response at the same time and hands the outcomes back in call order. Each call is {@code askNow}
 * on a stateless actor, so its body runs on a virtual thread of its own (the calls wait for HTTP and MCP answers; no
 * pool real thread is held), and the caller joins the futures those asks return, on the spot. A cancel is a message to
 * the response's actor, which owns the futures started so far and cancels them. No thread, latch or future of this class's own is made.
 *
 * <p>Two limits keep it from loading the machine. At most {@link #PER_RESPONSE} calls of one response run at once; the
 * others wait. And at most {@link #GLOBAL} calls run at once in the whole process, whichever conversation they belong
 * to: one actor owns the count ({@link ToolPermits}), a call is started once the actor has granted it a permit, and gives
 * the permit back as its body ends. Waiting for a permit is a join on a virtual thread.</p>
 *
 * <p>A cancelled turn ({@link CancelScope}) cancels the started calls' futures and the waits for a permit, and starts no
 * further call. A call that was not started, or was still running, is a cancelled outcome; a running call that still ends
 * later gives its permit back as it ends, and a wait for a permit that was cancelled leaves the queue (a permit already
 * granted to it comes back). No flag of this class is shared between threads.</p>
 */
public final class ParallelCalls {

    /** How many calls of one response run at once. */
    public static final int PER_RESPONSE = 8;
    /** How many calls run at once in the whole process. */
    public static final int GLOBAL = 8;

    /**
     * Where the bodies of the calls run, as {@code askNow} (a virtual thread of its own each). It holds no state and is never
     * closed: closing an actor waits for its running {@code askNow} work, and a cancelled call may still be running.
     */
    private static final ActorRef<Object> BODIES = new ActorRef<>("parallel-tool-calls", new Object());

    private static final ActorRef<ToolPermits> PERMITS = new ActorRef<>("tool-permits", new ToolPermits(GLOBAL));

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
        return run(calls, PER_RESPONSE, PERMITS, scope);
    }

    /**
     * What the cancel path of one response owns: the futures of the calls started so far, and whether the turn was
     * cancelled. Only its own actor's messages touch it, so the thread that waits and the thread that cancels share no flag.
     */
    private static final class Launched {
        private final List<CompletableFuture<?>> futures = new ArrayList<>();
        private boolean cancelled;

        /** Takes a started call or a wait for a permit; one taken after the cancel is cancelled at once. */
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
     * @param permits     the actor that owns the count of calls that may run at once in the whole process
     * @param scope       the turn's cancel scope
     * @return the outcomes, in call order
     */
    static <R> List<Outcome<R>> run(List<Call<R>> calls, int perResponse, ActorRef<ToolPermits> permits, CancelScope scope) {
        int n = calls.size();
        if (n == 0) return new ArrayList<>();
        ActorRef<Launched> launched = new ActorRef<>("parallel-calls", new Launched());
        CancelScope.Registration registration = scope.register(() -> launched.tell(Launched::cancelAll).exceptionally(e -> null));
        if (registration == null) {
            launched.close();
            return allCancelled(n);
        }
        try {
            // A call starts once the permit actor has granted it a permit; its body is an askNow, a virtual thread of its own,
            // and gives the permit back as it ends. The loop bounds one response; the permits bound the whole process.
            List<CompletableFuture<R>> futures = new ArrayList<>(n);
            List<CompletableFuture<R>> running = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                while (running.size() >= perResponse) {
                    try {
                        CompletableFuture.anyOf(running.toArray(new CompletableFuture[0])).join();
                    } catch (CompletionException | CancellationException finishedBadly) {
                        // a call that failed or was cancelled has ended too, and frees its slot; its outcome is read at the end
                    }
                    running.removeIf(CompletableFuture::isDone);
                }
                if (launched.ask(Launched::cancelled).join()) break;
                CompletableFuture<Void> turn = permits.ask(ToolPermits::acquire).join();
                launched.ask(l -> { l.add(turn); return null; }).join();
                try {
                    turn.join();
                } catch (CancellationException e) {
                    permits.tell(p -> p.abandon(turn));
                    break;
                }
                if (launched.ask(Launched::cancelled).join()) {
                    permits.tell(ToolPermits::release);
                    break;
                }
                Call<R> call = calls.get(i);
                CompletableFuture<R> started = BODIES.askNow(o -> runHolding(call, permits));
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

    /** The body of one call, on a virtual thread: it holds a permit until it ends, whether the turn was cancelled or not. */
    private static <R> R runHolding(Call<R> call, ActorRef<ToolPermits> permits) {
        try {
            return runCall(call);
        } finally {
            permits.tell(ToolPermits::release);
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
