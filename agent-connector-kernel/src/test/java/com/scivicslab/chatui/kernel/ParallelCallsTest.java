package com.scivicslab.chatui.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.scivicslab.chatui.core.provider.CancelScope;
import com.scivicslab.chatui.kernel.ParallelCalls.Call;
import com.scivicslab.chatui.kernel.ParallelCalls.Outcome;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ManagedThreadPool;
import org.junit.jupiter.api.Test;

/**
 * The guarantees of {@link ParallelCalls}, pinned as the actor guarantees are: outcomes in call order whichever call ends
 * first, at most {@code perResponse} calls at once with an actor made for a call only when its turn comes, a count of
 * calls at once across responses, and a cancelled turn that starts nothing more and stops waiting.
 */
class ParallelCallsTest {

    /** A scope a test cancels by hand; its state is owned by an actor. */
    static final class TestScope implements CancelScope {
        private static final class State {
            final List<Runnable> cancellers = new ArrayList<>();
            boolean cancelled;
        }

        private final ActorRef<State> state = new ActorRef<>("test-scope", new State());

        @Override public Registration register(Runnable canceller) {
            boolean accepted = state.ask(s -> {
                if (s.cancelled) return false;
                s.cancellers.add(canceller);
                return true;
            }).join();
            if (!accepted) return null;
            return () -> state.tell(s -> s.cancellers.remove(canceller));
        }

        @Override public boolean isCancelled() { return state.ask(s -> s.cancelled).join(); }

        void cancel() {
            List<Runnable> toRun = state.ask(s -> {
                s.cancelled = true;
                return new ArrayList<>(s.cancellers);
            }).join();
            toRun.forEach(Runnable::run);
        }
    }

    /** Where the work of {@link #apart} runs; apart from the pool of the calls under test. */
    private static final ManagedThreadPool APART = new ManagedThreadPool(32);

    /** Runs {@code work} apart from the test, as a conversation's turn runs: one ask on an actor, on a managed pool. */
    private static <T> CompletableFuture<T> apart(java.util.function.Supplier<T> work) {
        ActorRef<java.util.function.Supplier<T>> turn = new ActorRef<>("test-turn", work);
        CompletableFuture<T> result = turn.ask(java.util.function.Supplier::get, APART);
        result.whenComplete((v, e) -> turn.tell(t -> turn.close()));
        return result;
    }

    /** The pool of calls that may run at once in the whole process, as the managed pool the production code shares. */
    private static ActorRef<ToolPermits> permits(int n) {
        return new ActorRef<>("permits", new ToolPermits(n));
    }

    @Test
    void outcomesAreInCallOrderEvenWhenALaterCallEndsFirst() throws Exception {
        CompletableFuture<Void> secondDone = new CompletableFuture<>();
        List<Call<String>> calls = List.of(
                () -> { Waits.join(secondDone, 5000, "second call ended"); return "first"; },
                () -> { try { return "second"; } finally { secondDone.complete(null); } },
                () -> "third");

        List<Outcome<String>> outcomes = ParallelCalls.run(calls, 8, permits(8), CancelScope.NEVER);

        assertEquals(List.of("first", "second", "third"), outcomes.stream().map(Outcome::value).toList());
    }

    @Test
    void aCallThatThrowsIsItsOwnOutcomeAndTheOthersAreUnaffected() {
        List<Call<String>> calls = List.of(() -> "a", () -> { throw new IllegalStateException("boom"); }, () -> "c");

        List<Outcome<String>> outcomes = ParallelCalls.run(calls, 8, permits(8), CancelScope.NEVER);

        assertEquals("a", outcomes.get(0).value());
        assertEquals("boom", outcomes.get(1).failure().getMessage());
        assertFalse(outcomes.get(1).cancelled());
        assertEquals("c", outcomes.get(2).value());
    }

    @Test
    void atMostEightRunAtOnceOfTwentyCalls_andTheyDoRunEightAtOnce() {
        AtomicInteger now = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        List<Call<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            int index = i;
            calls.add(() -> {
                most.accumulateAndGet(now.incrementAndGet(), Math::max);
                try { Waits.pause(150); } finally { now.decrementAndGet(); }
                return index;
            });
        }

        List<Outcome<Integer>> outcomes = ParallelCalls.run(calls, 8, permits(8), CancelScope.NEVER);

        assertEquals(8, most.get(), "eight at once, no more");
        for (int i = 0; i < 20; i++) assertEquals(i, outcomes.get(i).value(), "call order");
    }

    private static int mostAtOnce(int calls, int perResponse, int permits) {
        AtomicInteger now = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        List<Call<Integer>> list = new ArrayList<>();
        for (int i = 0; i < calls; i++) {
            list.add(() -> {
                most.accumulateAndGet(now.incrementAndGet(), Math::max);
                try { Waits.pause(100); } finally { now.decrementAndGet(); }
                return 1;
            });
        }
        ParallelCalls.run(list, perResponse, permits(permits), CancelScope.NEVER);
        return most.get();
    }

    @Test
    void theCapOfOneResponseHoldsOnItsOwn() {
        assertEquals(3, mostAtOnce(10, 3, 100));
    }

    @Test
    void theCountAcrossTheProcessHoldsOnItsOwn() {
        assertEquals(4, mostAtOnce(10, 100, 4));
    }

    @Test
    void aCallsActorIsMadeOnlyWhenItsTurnComes() throws Exception {
        AtomicInteger started = new AtomicInteger();
        CompletableFuture<Void> hold = new CompletableFuture<>();
        List<Call<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) calls.add(() -> { started.incrementAndGet(); Waits.join(hold, 10000, "hold released"); return 1; });

        CompletableFuture<List<Outcome<Integer>>> run = apart(() -> ParallelCalls.run(calls, 8, permits(8), CancelScope.NEVER));
        Waits.pause(500);
        assertEquals(8, started.get(), "the other twelve have not begun, and have no actor yet");
        hold.complete(null);
        Waits.join(run, 20000, "run");
        assertEquals(20, started.get());
    }

    @Test
    void theCountAcrossResponsesHoldsToo() throws Exception {
        ActorRef<ToolPermits> shared = permits(8);
        AtomicInteger now = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        List<Call<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            calls.add(() -> {
                most.accumulateAndGet(now.incrementAndGet(), Math::max);
                try { Waits.pause(150); } finally { now.decrementAndGet(); }
                return 1;
            });
        }
        List<CompletableFuture<List<Outcome<Integer>>>> responses = new ArrayList<>();
        for (int r = 0; r < 3; r++) {
            responses.add(apart(() -> ParallelCalls.run(calls, 8, shared, CancelScope.NEVER)));
        }
        for (var r : responses) Waits.join(r, 20000, "r");

        assertEquals(8, most.get(), "three responses of eight calls: still eight at once in all");
        Waits.pause(200);
        assertEquals(8, (int) shared.ask(ToolPermits::free).join(), "every permit is back");
    }

    @Test
    void aCancelledTurnStartsNothingMoreStopsWaitingAndAsksTheRunningCallsToEnd() throws Exception {
        TestScope scope = new TestScope();
        AtomicInteger started = new AtomicInteger();
        CompletableFuture<Void> hold = new CompletableFuture<>();
        List<Call<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) calls.add(() -> { started.incrementAndGet(); Waits.join(hold, 10000, "hold released"); return 1; });
        ActorRef<ToolPermits> shared = permits(8);
        CompletableFuture<List<Outcome<Integer>>> run = apart(() -> ParallelCalls.run(calls, 8, shared, scope));
        Waits.pause(400);
        long cancelledAt = System.nanoTime();
        scope.cancel();

        List<Outcome<Integer>> outcomes = Waits.join(run, 5000, "run");

        assertTrue((System.nanoTime() - cancelledAt) / 1e9 < 2, "it stopped waiting at the cancel, not when the calls ended");
        assertEquals(20, outcomes.size());
        assertTrue(outcomes.stream().allMatch(Outcome::cancelled), "none had ended, none was started after the cancel");
        assertEquals(8, started.get(), "no call began after the cancel");
        hold.complete(null);
        Waits.pause(400);
        assertEquals(8, (int) shared.ask(ToolPermits::free).join(), "the permits of the abandoned calls come back when they end");
    }

    /** Takes every one of the process's slots with calls that wait for {@code hold}; returns when all of them run. */
    private static CompletableFuture<List<Outcome<Integer>>> takeEveryGlobalSlot(CompletableFuture<Void> hold) throws Exception {
        AtomicInteger running = new AtomicInteger();
        CompletableFuture<Void> allRunning = new CompletableFuture<>();
        List<Call<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < ParallelCalls.GLOBAL; i++) {
            calls.add(() -> { if (running.incrementAndGet() == ParallelCalls.GLOBAL) allRunning.complete(null); Waits.join(hold, 20000, "hold released"); return 1; });
        }
        CompletableFuture<List<Outcome<Integer>>> holders = apart(() -> ParallelCalls.run(calls, CancelScope.NEVER));
        Waits.join(allRunning, 10000, "every slot is taken");
        return holders;
    }

    @Test
    void aTurnCancelledWhileEverySlotOfTheProcessIsTakenReturnsAtOnceAndNoCallOfItEverRuns() throws Exception {
        CompletableFuture<Void> hold = new CompletableFuture<>();
        CompletableFuture<List<Outcome<Integer>>> holders = takeEveryGlobalSlot(hold);
        TestScope scope = new TestScope();
        AtomicInteger started = new AtomicInteger();
        List<Call<Integer>> waiting = List.of(() -> started.incrementAndGet(), () -> started.incrementAndGet());
        CompletableFuture<List<Outcome<Integer>>> run = apart(() -> ParallelCalls.run(waiting, scope));
        Waits.pause(300);
        long cancelledAt = System.nanoTime();
        scope.cancel();

        List<Outcome<Integer>> outcomes = Waits.join(run, 3000, "run");

        assertTrue((System.nanoTime() - cancelledAt) / 1e9 < 2, "it stopped waiting for a slot at the cancel");
        assertTrue(outcomes.stream().allMatch(Outcome::cancelled));
        hold.complete(null);
        Waits.join(holders, 10000, "holders");
        Waits.pause(300);
        assertEquals(0, started.get(), "a call that waited for a slot did not run when the slot came free after the cancel");
    }

    @Test
    void theSlotsAreAllFreeAgainAfterATurnThatWaitedForThemWasCancelled() throws Exception {
        CompletableFuture<Void> hold = new CompletableFuture<>();
        CompletableFuture<List<Outcome<Integer>>> holders = takeEveryGlobalSlot(hold);
        TestScope scope = new TestScope();
        List<Call<Integer>> waiting = new ArrayList<>();
        for (int i = 0; i < 4; i++) waiting.add(() -> 1);
        CompletableFuture<List<Outcome<Integer>>> run = apart(() -> ParallelCalls.run(waiting, scope));
        Waits.pause(300);
        scope.cancel();
        Waits.join(run, 3000, "run");
        hold.complete(null);
        Waits.join(holders, 10000, "holders");

        List<Call<Integer>> again = new ArrayList<>();
        for (int i = 0; i < ParallelCalls.GLOBAL; i++) again.add(() -> { Waits.pause(100); return 1; });
        List<Outcome<Integer>> outcomes = Waits.join(apart(() -> ParallelCalls.run(again, CancelScope.NEVER)), 3000, "again");

        assertTrue(outcomes.stream().noneMatch(Outcome::cancelled));
        assertEquals(ParallelCalls.GLOBAL, outcomes.size());
    }

    @Test
    void aTurnAlreadyCancelledStartsNothing() {
        TestScope scope = new TestScope();
        scope.cancel();
        AtomicInteger started = new AtomicInteger();
        List<Call<Integer>> calls = List.of(() -> started.incrementAndGet(), () -> started.incrementAndGet());

        List<Outcome<Integer>> outcomes = ParallelCalls.run(calls, 8, permits(8), scope);

        assertEquals(0, started.get());
        assertTrue(outcomes.stream().allMatch(Outcome::cancelled));
    }

    @Test
    void aCancelKeepsTheOutcomesOfTheCallsThatHadEndedAndCancelsTheRest() throws Exception {
        TestScope scope = new TestScope();
        CompletableFuture<Void> hold = new CompletableFuture<>();
        List<Call<String>> calls = List.of(() -> "a", () -> "b", () -> { Waits.join(hold, 10000, "hold released"); return "c"; });
        CompletableFuture<List<Outcome<String>>> run = apart(() -> ParallelCalls.run(calls, 8, permits(8), scope));
        Waits.pause(400);
        scope.cancel();

        List<Outcome<String>> outcomes = Waits.join(run, 5000, "run");

        assertEquals("a", outcomes.get(0).value());
        assertEquals("b", outcomes.get(1).value());
        assertTrue(outcomes.get(2).cancelled(), "the running call is a cancelled outcome");
        hold.complete(null);
        Waits.pause(200);   // its late end is told to a closed coordinator and dropped
    }

    @Test
    void theBodyOfACallRunsOnAVirtualThread() {
        List<Call<Boolean>> calls = new ArrayList<>();
        for (int i = 0; i < 5; i++) calls.add(() -> Thread.currentThread().isVirtual());

        List<Outcome<Boolean>> outcomes = ParallelCalls.run(calls, 8, permits(8), CancelScope.NEVER);

        assertEquals(5, outcomes.size());
        assertTrue(outcomes.stream().allMatch(o -> Boolean.TRUE.equals(o.value())), "every body ran on a virtual thread");
    }

    @Test
    void theDefaultLimitIsEightCallsAtOnceInTheWholeProcess() throws Exception {
        AtomicInteger now = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        List<Call<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            calls.add(() -> {
                most.accumulateAndGet(now.incrementAndGet(), Math::max);
                try { Waits.pause(150); } finally { now.decrementAndGet(); }
                return 1;
            });
        }
        List<CompletableFuture<List<Outcome<Integer>>>> responses = new ArrayList<>();
        for (int r = 0; r < 3; r++) responses.add(apart(() -> ParallelCalls.run(calls, CancelScope.NEVER)));
        for (var r : responses) Waits.join(r, 20000, "response");

        assertEquals(ParallelCalls.GLOBAL, most.get(), "three responses of eight calls on the default permits: eight at once, no more");
    }

    @Test
    void noCallsIsAnEmptyAnswerAtOnce() {
        assertTrue(ParallelCalls.run(List.<Call<String>>of(), 8, permits(8), CancelScope.NEVER).isEmpty());
    }
}
