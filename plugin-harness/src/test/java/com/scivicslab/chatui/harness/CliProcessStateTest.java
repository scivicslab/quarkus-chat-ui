package com.scivicslab.chatui.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.scivicslab.chatui.kernel.SyncWaiter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the state the reader, the turn and the tools share promises per way of sending to its owner: an event told by the reader
 * reaches the turn or the autonomous queue by the turn flag as it is when the event arrives (a {@code tell} keeps the order),
 * a wait for the turn's next event is cancelled by {@code cancel()} and ends as an interruption, as the thread interrupt did,
 * and a call parked from another thread is answered through the owner.
 */
class CliProcessStateTest {

    @Test
    void anEventToldWhileNoTurnRunsIsAutonomousAndOneToldDuringATurnIsTheTurns() throws Exception {
        CliProcess process = new CliProcess("claude", "K", CliConfig.defaults(null));
        process.routeEvent(StreamEvent.text("assistant", "by itself"));
        assertTrue(process.hasAutonomousEvent());
        assertEquals("by itself", process.pollAutonomousEvent(0).content());
        process.routeEvent(StreamEvent.text("result", null));   // the CLI's own turn ends, so it is not part-way through one
        assertEquals("result", process.pollAutonomousEvent(0).type());

        process.beginTurn();
        process.routeEvent(StreamEvent.text("assistant", "for the prompt"));
        assertEquals("for the prompt", process.pollTurnEvent(1_000).content());
        assertTrue(!process.hasAutonomousEvent());
    }

    @Test
    void theResultEndsTheTurnForTheEventsAfterIt() throws Exception {
        CliProcess process = new CliProcess("claude", "K", CliConfig.defaults(null));
        process.beginTurn();
        process.routeEvent(StreamEvent.text("result", null));
        assertTrue(!process.isTurnActive(), "the result is the turn boundary");
        process.routeEvent(StreamEvent.text("assistant", "after"));
        assertTrue(process.hasAutonomousEvent());
    }

    @Test
    void aParkedCallFromAnotherThreadIsAnsweredThroughTheOwner() throws Exception {
        CliProcess process = new CliProcess("claude", "K", CliConfig.defaults(null));
        process.beginTurn();
        try (SyncWaiter<String> call = waiter()) {
            Thread.ofVirtual().start(() -> process.park("calc", "{}", tellTo(call))).join();
            StreamEvent parked = process.pollTurnEvent(5_000);
            assertEquals(StreamEvent.PARKED_CALL, parked.type());
            assertNull(call.await(0, () -> { }), "the call waits until the conversation has answered it");
            process.answer(parked.toolUseId(), "42");
            assertEquals("42", call.await(5_000, () -> { }));
            process.answer(parked.toolUseId(), "43");   // a second answer finds no waiter
            assertEquals("42", call.await(0, () -> { }), "the waiter was told once");
        }
    }


    /** A waiter for a parked call: the call's answer is told to its actor, as the conversation's waiter does. */
    private static SyncWaiter<String> waiter() {
        return new SyncWaiter<>("test-call-waiter");
    }

    private static java.util.function.Consumer<String> tellTo(SyncWaiter<String> waiter) {
        return text -> waiter.actor().tell(slot -> slot.answer(text));
    }

    @Test
    void aCallParkedWhenNoTurnRunsIsAnsweredAtOnceWithAnError() throws Exception {
        CliProcess process = new CliProcess("claude", "K", CliConfig.defaults(null));
        try (SyncWaiter<String> call = waiter()) {
            process.park("calc", "{}", tellTo(call));
            String answer = call.await(5_000, () -> { });
            assertTrue(answer.startsWith("error: no turn"), answer);
        }
    }

    @Test
    void cancelEndsAWaitForTheTurnsNextEventAsAnInterruption(@TempDir Path dir) throws Exception {
        Path script = dir.resolve("fake-claude");
        Files.writeString(script, "#!/bin/bash\nread line\nsleep 60\n");
        assertTrue(script.toFile().setExecutable(true));
        CliProcess process = new CliProcess(script.toString(), "K", CliConfig.defaults(null));
        CompletableFuture<Integer> turn = CompletableFuture.supplyAsync(() -> {
            try {
                return process.sendPrompt("hello", e -> { });
            } catch (java.io.IOException e) {
                return -99;
            }
        }, command -> Thread.ofVirtual().start(command));
        Thread.sleep(500);   // the turn waits for the CLI's first event
        long cancelledAt = System.nanoTime();
        process.cancel();
        assertEquals(-1, turn.get(5, TimeUnit.SECONDS), "an interrupted turn returns -1");
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelledAt) < 2_000);
        assertThrows(InterruptedException.class, () -> process.pollTurnEvent(10),
                "the turn stays interrupted until the next prompt begins");
        process.beginTurn();
        assertNull(process.pollTurnEvent(10), "nothing is left in the turn queue");
    }

    /**
     * A cancel that arrives while the process and its reader job are being started is not lost, and breaks nothing: over 200
     * rounds with the cancel sent a little earlier or later each time, the prompt ends (cancelled, or failed because its
     * process was stopped), no other exception comes out, and no process is left running.
     */
    @Test
    void aCancelWhileTheProcessAndItsReaderStartAreNotLost(@TempDir Path dir) throws Exception {
        Path script = dir.resolve("fake-claude");
        Files.writeString(script, "#!/bin/bash\nread line\nsleep 30\n");
        assertTrue(script.toFile().setExecutable(true));
        for (int round = 0; round < 200; round++) {
            CliProcess process = new CliProcess(script.toString(), "K", CliConfig.defaults(null));
            java.util.concurrent.CountDownLatch began = new java.util.concurrent.CountDownLatch(1);
            process.startBegan = began::countDown;
            Thread[] promptThread = new Thread[1];
            CompletableFuture<Object> prompt = CompletableFuture.supplyAsync(() -> {
                promptThread[0] = Thread.currentThread();
                try {
                    return process.sendPrompt("hello", e -> { });
                } catch (java.io.IOException ended) {
                    return ended;   // the process was stopped under the prompt: a cancel's visible result
                }
            }, command -> Thread.ofVirtual().start(command));
            assertTrue(began.await(10, TimeUnit.SECONDS));   // the prompt's start has begun: a cancel now comes during it
            if (round % 4 != 0) Thread.sleep(java.time.Duration.ofNanos((round % 4) * 700_000L));   // at once, or 0.7 to 2.1 ms later
            process.cancel();
            Object outcome;
            try {
                outcome = prompt.get(15, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException hung) {
                throw new AssertionError("round " + round + " hung: alive=" + process.isAlive() + " turnActive=" + process.isTurnActive()
                        + "\n" + java.util.Arrays.stream(promptThread[0].getStackTrace()).limit(14).map(StackTraceElement::toString).collect(java.util.stream.Collectors.joining("\n")));
            } catch (java.util.concurrent.ExecutionException unexpected) {
                throw new AssertionError("round " + round + ": the prompt failed with " + unexpected.getCause(), unexpected.getCause());
            }
            assertTrue(outcome instanceof Integer || outcome instanceof java.io.IOException,
                    "round " + round + ": " + outcome);
            assertTrue(!process.isAlive(), "round " + round + ": the cancel was lost, the process still runs");
        }
    }

    /** A setter on one thread and the turn's own update of the session id on another do not overwrite each other. */
    @Test
    void twoThreadsUpdatingTheOptionsLoseNeitherUpdate() throws Exception {
        for (int round = 0; round < 200; round++) {
            CliProcess process = new CliProcess("claude", "K", CliConfig.defaults(null));
            CompletableFuture<Void> a = CompletableFuture.runAsync(() -> process.updateConfig(c -> c.withModel("m")),
                    command -> Thread.ofVirtual().start(command));
            CompletableFuture<Void> b = CompletableFuture.runAsync(() -> process.updateConfig(c -> c.withSessionId("s")),
                    command -> Thread.ofVirtual().start(command));
            a.get(5, TimeUnit.SECONDS);
            b.get(5, TimeUnit.SECONDS);
            assertEquals("m", process.getConfig().model(), "round " + round);
            assertEquals("s", process.getConfig().sessionId(), "round " + round);
        }
    }
}
