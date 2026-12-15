package com.scivicslab.chatui.core.actor;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A conversation's work-frame update can be stopped and resumed without a restart (plan 390, step 3). */
class TimekeeperSuggestStopTest {

    private static final long MINUTE = TimeUnit.MINUTES.toMillis(1);
    private static final long T0 = 1_000_000L;

    private final AtomicInteger sent = new AtomicInteger();

    private Timekeeper clock() {
        Timekeeper k = new Timekeeper("project1/chat-01", null, null, e -> { }, Timekeeper.OFF, Timekeeper.OFF);
        k.suggestPromptEvery(10 * MINUTE, T0, sent::incrementAndGet);
        return k;
    }

    @Test
    void aStoppedTimekeeperSendsNoUpdate() {
        Timekeeper k = clock();
        k.setSuggestUpdateStopped(true);

        k.tick(T0 + 10 * MINUTE);
        k.tick(T0 + 100 * MINUTE);

        assertEquals(0, sent.get());
        assertTrue(k.suggestUpdateStopped());
    }

    @Test
    void resumingSendsAgainAtTheNextCheck() {
        Timekeeper k = clock();
        k.setSuggestUpdateStopped(true);
        k.tick(T0 + 10 * MINUTE);
        assertEquals(0, sent.get());

        k.setSuggestUpdateStopped(false);
        k.tick(T0 + 10 * MINUTE + 30_000);

        assertEquals(1, sent.get());
        assertFalse(k.suggestUpdateStopped());
    }
}
