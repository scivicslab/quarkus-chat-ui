package com.scivicslab.chatui.kernel;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link StateOwner} promises per way of sending to the owner: {@code run} and {@code ask} answer after every message
 * before them; {@code tell} keeps its order; {@code tellAfter} is a message of the owner after its delay.
 */
class StateOwnerTest {

    static final class State {
        final List<String> log = new ArrayList<>();
        int count;
    }

    @Test
    void tellsKeepTheirOrderAndAnAskAfterThemSeesThemAll() {
        try (StateOwner<State> owner = new StateOwner<>("t-owner", new State())) {
            for (int i = 0; i < 100; i++) {
                int n = i;
                owner.tell(s -> s.log.add("e" + n));
            }
            List<String> seen = owner.ask(s -> List.copyOf(s.log));
            assertEquals(100, seen.size());
            for (int i = 0; i < 100; i++) assertEquals("e" + i, seen.get(i));
        }
    }

    @Test
    void manyThreadsChangingTheStateLoseNoChange() throws Exception {
        try (StateOwner<State> owner = new StateOwner<>("t-owner-many", new State())) {
            // Callers from outside the actors: each is a job, and the test joins their results.
            List<BlockingJob<Void>> callers = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                callers.add(BlockingJob.start("t-caller-" + t, () -> {
                    for (int i = 0; i < 250; i++) owner.run(s -> s.count++);
                    return null;
                }, null));
            }
            for (BlockingJob<Void> caller : callers) caller.result().get(30, TimeUnit.SECONDS);
            assertEquals(2000, (int) owner.ask(s -> s.count));
        }
    }

    @Test
    void anExceptionInAChangeReachesTheCallerAndTheOwnerGoesOn() {
        try (StateOwner<State> owner = new StateOwner<>("t-fail", new State())) {
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> owner.run(s -> { throw new IllegalStateException("broken"); }));
            assertEquals("broken", e.getMessage());
            assertEquals(0, (int) owner.ask(s -> s.count));
        }
    }

    /** A delayed change is a message like any other: it runs after the messages sent before its time, not at once. */
    @Test
    void aDelayedChangeRunsLaterAsAMessageOfTheOwner() throws Exception {
        try (StateOwner<State> owner = new StateOwner<>("t-after", new State())) {
            // The one wait of this test: the scheduler's tick is the only thing that can end it, and nothing the code
            // under test waits on is involved.
            CompletableFuture<List<String>> fired = new CompletableFuture<>();
            owner.tellAfter(50, s -> {
                s.log.add("late");
                fired.complete(List.copyOf(s.log));
            });
            owner.tell(s -> s.log.add("now"));
            assertEquals(List.of("now"), owner.ask(s -> List.copyOf(s.log)), "the delayed change has not run yet");
            assertEquals(List.of("now", "late"), fired.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void aDelayedChangeWhoseOwnerClosedIsDropped() {
        StateOwner<State> owner = new StateOwner<>("t-after-closed", new State());
        owner.tellAfter(10_000, s -> s.count++);
        owner.close();
        assertTrue(!owner.isAlive());
    }
}
