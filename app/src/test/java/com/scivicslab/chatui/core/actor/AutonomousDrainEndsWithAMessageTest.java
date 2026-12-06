package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An autonomous turn is drained on a virtual thread so the poll message returns at once; when the drain ends, the end
 * arrives as {@code onAutonomousComplete}, a message to the conversation itself, which clears {@code busy}.
 * Both ways to end are covered: the drain returns a value, and the drain throws.
 */
class AutonomousDrainEndsWithAMessageTest {

    private static final class Draining implements LlmProvider {
        final boolean fail;
        final CountDownLatch inDrain = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Draining(boolean fail) { this.fail = fail; }
        @Override public String id() { return "fake"; }
        @Override public String displayName() { return "Fake"; }
        @Override public List<ModelEntry> getAvailableModels() { return List.of(new ModelEntry("m1", "local", "s")); }
        @Override public String getCurrentModel() { return "m1"; }
        @Override public void setModel(String model) {}
        @Override public void cancel() { release.countDown(); }
        @Override public String requestMessagesJson() { return "[]"; }
        @Override public void sendPrompt(String p, String m, Consumer<ChatEvent> e, ProviderContext c) {}
        @Override public boolean supportsAutonomousEvents() { return true; }
        @Override public boolean hasAutonomousActivity() { return true; }
        @Override public boolean drainAutonomousActivity(Consumer<ChatEvent> emitter) {
            inDrain.countDown();
            try { release.await(30, TimeUnit.SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            if (fail) throw new IllegalStateException("the drain failed");
            return true;
        }
    }

    private static void run(boolean fail) throws Exception {
        IIActorSystem system = new IIActorSystem("autonomous-drain-" + fail);
        try {
            Draining provider = new Draining(fail);
            ChatSessionIIAR chat = new ChatSessionIIAR("chat", provider, Optional.empty(), null, system);
            system.addIIActor(chat);
            ActorRef<LlmProvider> providerRef = chat.<LlmProvider>createChild(chat.getName() + ".provider", provider);
            chat.tellNow(a -> ((ChatSession) a).setProviderName(providerRef.getName())).get(5, TimeUnit.SECONDS);
            ActorRef<ChatSession> ref = chat.asChatSessionRef();

            // The poll message returns while the drain is still running, with busy set.
            ref.tell(c -> c.pollAutonomousActivity(ref)).get(10, TimeUnit.SECONDS);
            assertTrue(provider.inDrain.await(10, TimeUnit.SECONDS), "the drain started");
            assertTrue(ref.ask(c -> c.isBusy()).get(5, TimeUnit.SECONDS), "busy while the drain runs");

            // The drain ends (value or exception); the end comes back as a message and busy returns to false.
            provider.release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean busy = true;
            while (busy && System.nanoTime() < deadline) {
                busy = ref.ask(c -> c.isBusy()).get(5, TimeUnit.SECONDS);
                if (busy) Thread.sleep(20);
            }
            assertFalse(busy, "busy returned to false after the drain " + (fail ? "threw" : "returned"));
        } finally {
            system.terminate();
        }
    }

    @Test
    void busyReturnsToFalseWhenTheDrainReturnsAValue() throws Exception {
        run(false);
    }

    @Test
    void busyReturnsToFalseWhenTheDrainEndsWithAnException() throws Exception {
        run(true);
    }
}
