package com.scivicslab.chatui.audittrail;

import com.scivicslab.chatui.testing.Waits;
import com.scivicslab.pojoactor.core.ActorSystem;
import io.smallrye.mutiny.helpers.test.AssertSubscriber;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PooledStreamTest {

    @Test
    void elementsComeInOrderAndTheStreamEndsWhenTheWorkEnds() {
        ActorSystem system = new ActorSystem("pooled-stream-test");
        try {
            AssertSubscriber<String> sub = PooledStream.of(system.getManagedThreadPool(), send -> {
                send.accept("a");
                Waits.pause(20);                        // blocking work is what the pool is for
                send.accept("b");
            }, t -> "failed").subscribe().withSubscriber(AssertSubscriber.create(Long.MAX_VALUE));

            sub.awaitCompletion(Duration.ofSeconds(5));
            assertEquals(List.of("a", "b"), sub.getItems());
        } finally {
            system.terminate();
        }
    }

    @Test
    void aFailureBecomesTheLastElementAndStillEndsTheStream() {
        ActorSystem system = new ActorSystem("pooled-stream-test-2");
        try {
            AssertSubscriber<String> sub = PooledStream.of(system.getManagedThreadPool(), send -> {
                send.accept("a");
                throw new IllegalStateException("boom");
            }, t -> "failed: " + t.getMessage()).subscribe().withSubscriber(AssertSubscriber.create(Long.MAX_VALUE));

            sub.awaitCompletion(Duration.ofSeconds(5));
            assertEquals(List.of("a", "failed: boom"), sub.getItems());
        } finally {
            system.terminate();
        }
    }
}
