package com.scivicslab.chatui.openaicompat;

import com.scivicslab.chatui.testing.Waits;
import com.scivicslab.chatui.openaicompat.client.HttpCallbacks;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The callbacks pool's real threads are not daemons, so they must not stay once the pool is idle: a plain JVM would not exit. */
class HttpCallbacksTest {

    @Test
    void idleThreadsOfTheCallbacksPoolEndAndTheNextTaskMakesNewOnes() throws Exception {
        CompletableFuture<Void> ran = new CompletableFuture<>();
        HttpCallbacks.POOL.execute(() -> ran.complete(null));
        Waits.join(ran, 5000, "the first task ran");
        assertTrue(HttpCallbacks.POOL.getPoolSize() >= 1, "a thread was made for the task");

        Waits.until(100, 10_000, () -> HttpCallbacks.POOL.getPoolSize() == 0);
        assertEquals(0, HttpCallbacks.POOL.getPoolSize(), "the idle threads ended");

        CompletableFuture<Void> again = new CompletableFuture<>();
        HttpCallbacks.POOL.execute(() -> again.complete(null));
        Waits.join(again, 5000, "the pool still works");
    }
}
