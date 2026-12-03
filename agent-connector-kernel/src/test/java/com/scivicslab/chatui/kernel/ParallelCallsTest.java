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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.scivicslab.pojoactor.core.ManagedThreadPool;
import org.junit.jupiter.api.Test;

/**
 * The guarantees of {@link ParallelCalls}, pinned as the actor guarantees are: outcomes in call order whichever call ends
 * first, at most {@code perResponse} calls at once with an actor made for a call only when its turn comes, a count of
 * calls at once across responses, and a cancelled turn that starts nothing more and stops waiting.
 */
class ParallelCallsTest {

    /** A scope a test cancels by hand. */
    static final class TestScope implements CancelScope {
        private final List<Runnable> cancellers = new ArrayList<>();
        private boolean cancelled;

        @Override public synchronized Registration register(Runnable canceller) {
            if (cancelled) return null;
            cancellers.add(canceller);
            return () -> { synchronized (this) { cancellers.remove(canceller); } };
        }

        @Override public synchronized boolean isCancelled() { return cancelled; }

        void cancel() {
            List<Runnable> toRun;
            synchronized (this) {
                cancelled = true;
                toRun = new ArrayList<>(cancellers);
            }
            toRun.forEach(Runnable::run);
        }
    }

    /** Runs {@code work} on a thread of its own, as a conversation's turn runs apart from the test. */
    private static <T> CompletableFuture<T> apart(java.util.function.Supplier<T> work) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try { result.complete(work.get()); } catch (Throwable t) { result.completeExceptionally(t); }
        });
        return result;
    }

    /** The pool of calls that may run at once in the whole process, as the managed pool the production code shares. */
    private static ManagedThreadPool permits(int n) {
        return new ManagedThreadPool(n);
    }

    @Test
    void outcomesAreInCallOrderEvenWhenALaterCallEndsFirst() throws Exception {
        CountDownLatch secondDone = new CountDownLatch(1);
        List<Call<String>> calls = List.of(
                () -> { secondDone.await(5, TimeUnit.SECONDS); return "first"; },
                () -> { try { return "second"; } finally { secondDone.countDown(); } },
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
                try { Thread.sleep(150); } finally { now.decrementAndGet(); }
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
                try { Thread.sleep(100); } finally { now.decrementAndGet(); }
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
        CountDownLatch hold = new CountDownLatch(1);
        List<Call<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) calls.add(() -> { started.incrementAndGet(); hold.await(10, TimeUnit.SECONDS); return 1; });

        CompletableFuture<List<Outcome<Integer>>> run = apart(() -> ParallelCalls.run(calls, 8, permits(8), CancelScope.NEVER));
        Thread.sleep(500);
        assertEquals(8, started.get(), "the other twelve have not begun, and have no actor yet");
        hold.countDown();
        run.get(20, TimeUnit.SECONDS);
        assertEquals(20, started.get());
    }

    @Test
    void theCountAcrossResponsesHoldsToo() throws Exception {
        ManagedThreadPool shared = permits(8);
        AtomicInteger now = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        List<Call<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            calls.add(() -> {
                most.accumulateAndGet(now.incrementAndGet(), Math::max);
                try { Thread.sleep(150); } finally { now.decrementAndGet(); }
                return 1;
            });
        }
        List<CompletableFuture<List<Outcome<Integer>>>> responses = new ArrayList<>();
        for (int r = 0; r < 3; r++) {
            responses.add(apart(() -> ParallelCalls.run(calls, 8, shared, CancelScope.NEVER)));
        }
        for (var r : responses) r.get(20, TimeUnit.SECONDS);

        assertEquals(8, most.get(), "three responses of eight calls: still eight at once in all");
        Thread.sleep(200);
        assertEquals(0, shared.getActiveCount(), "every pool thread is free again");
    }

    @Test
    void aCancelledTurnStartsNothingMoreStopsWaitingAndAsksTheRunningCallsToEnd() throws Exception {
        TestScope scope = new TestScope();
        AtomicInteger started = new AtomicInteger();
        CountDownLatch hold = new CountDownLatch(1);
        List<Call<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) calls.add(() -> { started.incrementAndGet(); hold.await(10, TimeUnit.SECONDS); return 1; });
        ManagedThreadPool shared = permits(8);
        CompletableFuture<List<Outcome<Integer>>> run = apart(() -> ParallelCalls.run(calls, 8, shared, scope));
        Thread.sleep(400);
        long cancelledAt = System.nanoTime();
        scope.cancel();

        List<Outcome<Integer>> outcomes = run.get(5, TimeUnit.SECONDS);

        assertTrue((System.nanoTime() - cancelledAt) / 1e9 < 2, "it stopped waiting at the cancel, not when the calls ended");
        assertEquals(20, outcomes.size());
        assertTrue(outcomes.stream().allMatch(Outcome::cancelled), "none had ended, none was started after the cancel");
        assertEquals(8, started.get(), "no call began after the cancel");
        hold.countDown();
        Thread.sleep(400);
        assertEquals(0, shared.getActiveCount(), "the threads of the abandoned calls come back when they end");
    }

    /** Takes every one of the process's slots with calls that wait for {@code hold}; returns when all of them run. */
    private static CompletableFuture<List<Outcome<Integer>>> takeEveryGlobalSlot(CountDownLatch hold) throws Exception {
        CountDownLatch running = new CountDownLatch(ParallelCalls.GLOBAL);
        List<Call<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < ParallelCalls.GLOBAL; i++) {
            calls.add(() -> { running.countDown(); hold.await(20, TimeUnit.SECONDS); return 1; });
        }
        CompletableFuture<List<Outcome<Integer>>> holders = apart(() -> ParallelCalls.run(calls, CancelScope.NEVER));
        assertTrue(running.await(10, TimeUnit.SECONDS), "every slot is taken");
        return holders;
    }

    @Test
    void aTurnCancelledWhileEverySlotOfTheProcessIsTakenReturnsAtOnceAndNoCallOfItEverRuns() throws Exception {
        CountDownLatch hold = new CountDownLatch(1);
        CompletableFuture<List<Outcome<Integer>>> holders = takeEveryGlobalSlot(hold);
        TestScope scope = new TestScope();
        AtomicInteger started = new AtomicInteger();
        List<Call<Integer>> waiting = List.of(() -> started.incrementAndGet(), () -> started.incrementAndGet());
        CompletableFuture<List<Outcome<Integer>>> run = apart(() -> ParallelCalls.run(waiting, scope));
        Thread.sleep(300);
        long cancelledAt = System.nanoTime();
        scope.cancel();

        List<Outcome<Integer>> outcomes = run.get(3, TimeUnit.SECONDS);

        assertTrue((System.nanoTime() - cancelledAt) / 1e9 < 2, "it stopped waiting for a slot at the cancel");
        assertTrue(outcomes.stream().allMatch(Outcome::cancelled));
        hold.countDown();
        holders.get(10, TimeUnit.SECONDS);
        Thread.sleep(300);
        assertEquals(0, started.get(), "a call that waited for a slot did not run when the slot came free after the cancel");
    }

    @Test
    void theSlotsAreAllFreeAgainAfterATurnThatWaitedForThemWasCancelled() throws Exception {
        CountDownLatch hold = new CountDownLatch(1);
        CompletableFuture<List<Outcome<Integer>>> holders = takeEveryGlobalSlot(hold);
        TestScope scope = new TestScope();
        List<Call<Integer>> waiting = new ArrayList<>();
        for (int i = 0; i < 4; i++) waiting.add(() -> 1);
        CompletableFuture<List<Outcome<Integer>>> run = apart(() -> ParallelCalls.run(waiting, scope));
        Thread.sleep(300);
        scope.cancel();
        run.get(3, TimeUnit.SECONDS);
        hold.countDown();
        holders.get(10, TimeUnit.SECONDS);

        List<Call<Integer>> again = new ArrayList<>();
        for (int i = 0; i < ParallelCalls.GLOBAL; i++) again.add(() -> { Thread.sleep(100); return 1; });
        List<Outcome<Integer>> outcomes = apart(() -> ParallelCalls.run(again, CancelScope.NEVER)).get(3, TimeUnit.SECONDS);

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
        CountDownLatch hold = new CountDownLatch(1);
        List<Call<String>> calls = List.of(() -> "a", () -> "b", () -> { hold.await(10, TimeUnit.SECONDS); return "c"; });
        CompletableFuture<List<Outcome<String>>> run = apart(() -> ParallelCalls.run(calls, 8, permits(8), scope));
        Thread.sleep(400);
        scope.cancel();

        List<Outcome<String>> outcomes = run.get(5, TimeUnit.SECONDS);

        assertEquals("a", outcomes.get(0).value());
        assertEquals("b", outcomes.get(1).value());
        assertTrue(outcomes.get(2).cancelled(), "the running call is a cancelled outcome");
        hold.countDown();
        Thread.sleep(200);   // its late end is told to a closed coordinator and dropped
    }

    @Test
    void noCallsIsAnEmptyAnswerAtOnce() {
        assertTrue(ParallelCalls.run(List.<Call<String>>of(), 8, permits(8), CancelScope.NEVER).isEmpty());
    }
}
