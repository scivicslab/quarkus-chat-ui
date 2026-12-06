package com.scivicslab.chatui.kernel;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a synchronous caller gets from {@link SyncWaiter}: an answer told to its actor arrives once, a cancel and an interrupt end the wait. */
class SyncWaiterTest {

    @Test
    void anAnswerToldFromAnotherThreadReachesTheWaitingThread() throws Exception {
        try (SyncWaiter<String> waiter = new SyncWaiter<>("sw-answer")) {
            Thread.ofVirtual().start(() -> {
                sleepQuietly(50);
                waiter.actor().tell(s -> s.answer("hello"));
            });
            assertEquals("hello", waiter.await(5_000, () -> { }));
        }
    }

    @Test
    void theFirstAnswerWinsAndALaterOneIsIgnored() throws Exception {
        try (SyncWaiter<String> waiter = new SyncWaiter<>("sw-once")) {
            waiter.actor().tell(s -> s.answer("first"));
            waiter.actor().tell(s -> s.answer("second"));
            waiter.actor().tell(s -> s.cancel());
            assertEquals("first", waiter.await(1_000, () -> { }));
        }
    }

    @Test
    void aTimeOutReturnsNullAndRunsTheGiveUpOnce() throws Exception {
        AtomicInteger gaveUp = new AtomicInteger();
        try (SyncWaiter<String> waiter = new SyncWaiter<>("sw-timeout")) {
            assertNull(waiter.await(60, gaveUp::incrementAndGet));
        }
        assertEquals(1, gaveUp.get());
    }

    @Test
    void anAnswerToldWhileTheGiveUpRunsIsNotLost() throws Exception {
        try (SyncWaiter<String> waiter = new SyncWaiter<>("sw-late")) {
            String got = waiter.await(30, () -> waiter.actor().tell(s -> s.answer("late")));
            assertEquals("late", got, "the last look comes after the giving up");
        }
    }

    @Test
    void aCancelEndsTheWaitAsAnInterruption() {
        try (SyncWaiter<String> waiter = new SyncWaiter<>("sw-cancel")) {
            waiter.actor().tell(s -> s.cancel());
            assertThrows(InterruptedException.class, () -> waiter.await(1_000, () -> { }));
        }
    }

    @Test
    void anInterruptEndsTheWaitAndIsPassedOn() {
        try (SyncWaiter<String> waiter = new SyncWaiter<>("sw-interrupt")) {
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () -> waiter.await(10_000, () -> { }));
            assertTrue(!Thread.currentThread().isInterrupted(), "the exception took the flag, as a sleep does");
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
