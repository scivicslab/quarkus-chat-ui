package com.scivicslab.chatui.kernel;

import com.scivicslab.chatui.core.provider.CancelScope;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ManagedThreadPool;

import java.util.ArrayList;
import java.util.List;
import java.util.Collections;
import java.util.function.Consumer;

/**
 * Runs the calls of one response at the same time and hands the outcomes back in call order. A coordinator actor made for
 * the response starts each call as {@code tell(call, pool)} on an actor of its own; each call tells the coordinator how it ended, and
 * the coordinator tells the answer to the reader of the one synchronous caller ({@link SyncWaiter}). Nothing is waited on
 * but that reader, and no thread or future is made here.
 *
 * <p>Two limits keep it from loading the machine. At most {@link #PER_RESPONSE} calls of one response run at once; the
 * others wait, and an actor is made for a call only when its turn comes. And at most {@link #GLOBAL} calls run at once in
 * the whole process, whichever conversation they belong to: the calls run on one {@link ManagedThreadPool} of that size.</p>
 *
 * <p>A cancelled turn ({@link CancelScope}) tells the coordinator, which starts no further call and answers at once. A call that
 * was not started, or was still running, is a cancelled outcome; a running call that still ends later gives its pool thread
 * back as it ends, and a call still waiting for a pool thread does not run (it asks the coordinator and is refused). No flag
 * of this class is shared between threads.</p>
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
     * The plain object of one call's actor: the call, the coordinator it reports to, and where it is in the call order. The
     * call asks the coordinator whether it may begin (a call that waited for a pool thread while the turn was cancelled does not
     * run), runs, and tells the coordinator how it ended.
     */
    private static final class Work<R> {
        private final int index;
        private final Call<R> call;
        private final ActorRef<Fan<R>> coordinator;
        private ActorRef<Work<R>> self;

        Work(int index, Call<R> call, ActorRef<Fan<R>> coordinator) {
            this.index = index;
            this.call = call;
            this.coordinator = coordinator;
        }

        void setSelf(ActorRef<Work<R>> self) {
            this.self = self;
        }

        /** Runs on a pool thread, as the one message of this actor; the actor closes as the message ends. */
        void run() {
            Outcome<R> outcome;
            try {
                if (!mayBegin()) {
                    outcome = new Outcome<>(null, null, true);
                } else {
                    try {
                        outcome = new Outcome<>(call.run(), null, false);
                    } catch (Throwable t) {
                        outcome = new Outcome<>(null, t, false);
                    }
                }
                Outcome<R> told = outcome;
                coordinator.tell(f -> f.ended(index, told)).exceptionally(e -> null);   // a closed coordinator: the turn is over
            } finally {
                self.close();
            }
        }

        /** The one question this message asks: a closed coordinator, or one told of a cancel, says no. */
        private boolean mayBegin() {
            try {
                return coordinator.ask(Fan::mayBegin).join();
            } catch (RuntimeException closed) {
                return false;
            }
        }
    }

    /**
     * The plain object of the coordinator: what the response runs. Only its own messages touch it, and none of them waits: a
     * call's end is a message ({@link #ended}), and the answer goes to whoever {@link #start} was given.
     */
    private static final class Fan<R> {
        private final List<Call<R>> calls;
        private final int perResponse;
        private final ManagedThreadPool pool;
        private final List<Outcome<R>> outcomes;
        private ActorRef<Fan<R>> self;
        private Consumer<List<Outcome<R>>> answer;
        private int started;
        private int running;
        private int ended;
        private boolean cancelled;
        private boolean answered;

        Fan(List<Call<R>> calls, int perResponse, ManagedThreadPool pool) {
            this.calls = calls;
            this.perResponse = perResponse;
            this.pool = pool;
            this.outcomes = new ArrayList<>(Collections.nCopies(calls.size(), (Outcome<R>) null));
        }

        void setSelf(ActorRef<Fan<R>> self) {
            this.self = self;
        }

        /** @param answer told the outcomes, in call order, once: when every call has ended, or at the cancel */
        void start(Consumer<List<Outcome<R>>> answer) {
            this.answer = answer;
            launch();
        }

        /** Starts the calls whose turn has come: an actor is made for a call only now. */
        private void launch() {
            if (calls.isEmpty()) finish();
            while (!cancelled && !answered && started < calls.size() && running < perResponse) {
                int i = started++;
                running++;
                ActorRef<Work<R>> actor = new ActorRef<>("parallel-tool-call", new Work<>(i, calls.get(i), self));
                actor.tell(w -> w.setSelf(actor)).join();
                actor.tell(Work::run, pool);
            }
        }

        /** A call ended. */
        void ended(int index, Outcome<R> outcome) {
            if (answered) return;
            outcomes.set(index, outcome);
            running--;
            ended++;
            if (ended == calls.size()) finish();
            else launch();
        }

        boolean mayBegin() {
            return !cancelled && !answered;
        }

        /** The turn was cancelled: nothing more starts, and what has not ended is a cancelled outcome. */
        void cancelled() {
            cancelled = true;
            finish();
        }

        private void finish() {
            if (answered || answer == null) return;
            answered = true;
            List<Outcome<R>> all = new ArrayList<>(calls.size());
            for (Outcome<R> o : outcomes) all.add(o != null ? o : new Outcome<>(null, null, true));
            answer.accept(all);
        }
    }

    /** How long a response may wait for its calls: the longest wait a synchronous boundary takes. */
    private static final long WAIT_MILLIS = 2L * 24 * 60 * 60 * 1000;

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
        // This is a synchronous boundary: the caller is the turn's thread, which must return the outcomes. The coordinator tells
        // the reader's actor, and the thread looks at it (SyncWaiter).
        try (SyncWaiter<List<Outcome<R>>> reader = new SyncWaiter<>("parallel-calls-reader")) {
            Runnable cancel = () -> coordinator.tell(Fan::cancelled).exceptionally(e -> null);
            CancelScope.Registration registration = scope.register(cancel);
            try {
                if (registration == null) return allCancelled(calls.size());
                coordinator.tell(f -> f.start(outcomes -> reader.actor().tell(s -> s.answer(outcomes)).exceptionally(e -> null)));
                List<Outcome<R>> outcomes = reader.await(WAIT_MILLIS, cancel);
                return outcomes != null ? outcomes : allCancelled(calls.size());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return allCancelled(calls.size());
            } finally {
                if (registration != null) registration.close();
                coordinator.close();
            }
        }
    }

    private static <R> List<Outcome<R>> allCancelled(int n) {
        List<Outcome<R>> outcomes = new ArrayList<>(n);
        for (int i = 0; i < n; i++) outcomes.add(new Outcome<>(null, null, true));
        return outcomes;
    }
}
