package com.scivicslab.chatui.kernel;

import com.scivicslab.chatui.core.provider.CancelScope;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ManagedThreadPool;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * Runs the calls of one response at the same time and hands the outcomes back in call order. A coordinator actor made for
 * the response starts each call as {@code ask(call, pool)} on an actor of its own, and waits on the futures {@code ask}
 * returns; nothing else is waited on, and no thread or future is made here.
 *
 * <p>Two limits keep it from loading the machine. At most {@link #PER_RESPONSE} calls of one response run at once; the
 * others wait, and an actor is made for a call only when its turn comes. And at most {@link #GLOBAL} calls run at once in
 * the whole process, whichever conversation they belong to: the calls run on one {@link ManagedThreadPool} of that size.</p>
 *
 * <p>A cancelled turn ({@link CancelScope}) closes the coordinator: closing an actor interrupts the message it is running, so
 * its wait ends, and it starts no further call. A call that was not started, or was still running, is a cancelled outcome;
 * a running call that still ends later gives its pool thread back as it ends, and a call still waiting for a pool thread
 * does not run (it finds the coordinator closed). No flag of this class is shared between threads.</p>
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

    /** The plain object of one call's actor: the call, and the coordinator whose closing says the turn was cancelled. */
    private static final class Work<R> {
        private final Call<R> call;
        private final ActorRef<Fan<R>> coordinator;

        Work(Call<R> call, ActorRef<Fan<R>> coordinator) {
            this.call = call;
            this.coordinator = coordinator;
        }

        Outcome<R> run() {
            if (!coordinator.isAlive()) return new Outcome<>(null, null, true);
            try {
                return new Outcome<>(call.run(), null, false);
            } catch (Throwable t) {
                return new Outcome<>(null, t, false);
            }
        }
    }

    /** The plain object of the coordinator: what the response runs. Only its own message touches it. */
    private static final class Fan<R> {
        private final List<Call<R>> calls;
        private final int perResponse;
        private final ManagedThreadPool pool;
        private ActorRef<Fan<R>> self;

        Fan(List<Call<R>> calls, int perResponse, ManagedThreadPool pool) {
            this.calls = calls;
            this.perResponse = perResponse;
            this.pool = pool;
        }

        void setSelf(ActorRef<Fan<R>> self) {
            this.self = self;
        }

        List<Outcome<R>> runAll() {
            int n = calls.size();
            List<CompletableFuture<Outcome<R>>> futures = new ArrayList<>(n);
            try {
                for (int i = 0; i < n && self.isAlive(); i++) {
                    while (self.isAlive()) {
                        List<CompletableFuture<?>> running = new ArrayList<>();
                        for (CompletableFuture<Outcome<R>> f : futures) if (!f.isDone()) running.add(f);
                        if (running.size() < perResponse) break;
                        CompletableFuture.anyOf(running.toArray(new CompletableFuture<?>[0])).get();
                    }
                    if (!self.isAlive()) break;
                    ActorRef<Work<R>> actor = new ActorRef<>("parallel-tool-call", new Work<>(calls.get(i), self));
                    CompletableFuture<Outcome<R>> f = actor.ask(Work::run, pool);
                    f.whenComplete((outcome, failure) -> actor.close());
                    futures.add(f);
                }
                for (CompletableFuture<Outcome<R>> f : futures) f.get();
            } catch (InterruptedException e) {
                // the cancel closed this actor: what has not ended is a cancelled outcome
            } catch (ExecutionException e) {
                throw new IllegalStateException(e.getCause());
            }
            List<Outcome<R>> outcomes = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                CompletableFuture<Outcome<R>> f = i < futures.size() ? futures.get(i) : null;
                outcomes.add(f != null && f.isDone() && !f.isCompletedExceptionally()
                        ? f.getNow(null) : new Outcome<>(null, null, true));
            }
            return outcomes;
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
        Fan<R> fan = new Fan<>(calls, perResponse, pool);
        ActorRef<Fan<R>> coordinator = new ActorRef<>("parallel-calls", fan);
        fan.setSelf(coordinator);
        CancelScope.Registration registration = scope.register(coordinator::close);
        if (registration == null) coordinator.close();
        try {
            return coordinator.ask(Fan::runAll).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return allCancelled(calls.size());
        } catch (ExecutionException e) {
            if (e.getCause() instanceof com.scivicslab.pojoactor.core.ActorClosedException) return allCancelled(calls.size());
            throw new IllegalStateException(e.getCause());
        } finally {
            if (registration != null) registration.close();
            coordinator.close();
        }
    }

    private static <R> List<Outcome<R>> allCancelled(int n) {
        List<Outcome<R>> outcomes = new ArrayList<>(n);
        for (int i = 0; i < n; i++) outcomes.add(new Outcome<>(null, null, true));
        return outcomes;
    }
}
