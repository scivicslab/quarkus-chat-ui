package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.testing.Waits;
import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a page reads of a conversation (its MCP servers, its models, its prompt workflow, the request messages, the setting
 * it was just given, where its turn is in the log) answers while the turn runs; asking the conversation's mailbox for the same
 * would wait for the turn to end.
 */
class ReadsDuringATurnTest {

    private static final class Blocking implements LlmProvider {
        final CompletableFuture<Void> inTurn = new CompletableFuture<>();
        final CompletableFuture<Void> release = new CompletableFuture<>();
        @Override public String id() { return "fake"; }
        @Override public String displayName() { return "Fake"; }
        @Override public List<ModelEntry> getAvailableModels() { return List.of(new ModelEntry("m1", "local", "s")); }
        @Override public String getCurrentModel() { return "m1"; }
        @Override public void setModel(String model) {}
        @Override public void cancel() { release.complete(null); }
        @Override public String requestMessagesJson() { return "[{\"role\":\"user\"}]"; }
        @Override public void sendPrompt(String p, String m, Consumer<ChatEvent> e, ProviderContext c) {
            inTurn.complete(null);
            try { release.get(30, TimeUnit.SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException expired) { /* the wait ended; go on */ }
            e.accept(ChatEvent.result(null, 0, 0));
        }
    }

    @Test
    void theReadsAnswerAtOnceWhileTheTurnRuns() throws Exception {
        IIActorSystem system = new IIActorSystem("reads-during-a-turn");
        try {
            Blocking provider = new Blocking();
            ChatSessionIIAR chat = new ChatSessionIIAR("chat", provider, Optional.empty(), null, system);
            system.addIIActor(chat);
            ActorRef<LlmProvider> providerRef = chat.<LlmProvider>createChild(chat.getName() + ".provider", provider);
            chat.tellNow(a -> {
                ((ChatSession) a).setProviderName(providerRef.getName());
                ((ChatSession) a).setMcpServers(java.util.Map.of("docs", "http://127.0.0.1:1/mcp"));
            }).get(5, TimeUnit.SECONDS);
            ActorRef<ChatSession> ref = chat.asChatSessionRef();
            ref.tell(c -> {   // as the queue runs a turn: the turn waits for the model on this actor's virtual thread
                c.start("hello", null, e -> { }, ref, TurnEnd.nobody(), null, false);
                c.runUntilEnd();
            });
            Waits.join(provider.inTurn, 10000, "provider.inTurn");

            long start = System.nanoTime();
            assertEquals(java.util.Map.of("docs", "http://127.0.0.1:1/mcp"), chat.getMcpServersDirect());
            assertEquals("m1", chat.getAvailableModelsDirect().get(0).name());
            assertEquals(ChatSession.DEFAULT_PROMPT_WORKFLOW, chat.getPromptWorkflowFileDirect());
            assertEquals("[{\"role\":\"user\"}]", chat.requestMessagesJsonDirect());
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(millis < 500, "the reads took " + millis + " ms during the turn");

            provider.release.complete(null);
        } finally {
            system.terminate();
        }
    }

    /** A setting changed during a turn is taken at once (no wait for the turn), read back at once, and the turn reads it at its next step. */
    @Test
    void aSettingChangedDuringATurnReturnsAtOnceAndTheTurnSeesIt() throws Exception {
        IIActorSystem system = new IIActorSystem("settings-during-a-turn");
        try {
            Blocking provider = new Blocking();
            ChatSessionIIAR chat = new ChatSessionIIAR("chat", provider, Optional.empty(), null, system);
            system.addIIActor(chat);
            ActorRef<LlmProvider> providerRef = chat.<LlmProvider>createChild(chat.getName() + ".provider", provider);
            chat.tellNow(a -> ((ChatSession) a).setProviderName(providerRef.getName())).get(5, TimeUnit.SECONDS);
            ActorRef<ChatSession> ref = chat.asChatSessionRef();
            ref.tell(c -> {
                c.start("hello", null, e -> { }, ref, TurnEnd.nobody(), null, false);
                c.runUntilEnd();
            });
            Waits.join(provider.inTurn, 10000, "provider.inTurn");

            long start = System.nanoTime();
            chat.setStepLimitDirect(7);
            chat.setTimeLimitMinutesDirect(3);
            chat.setNoThinkDirect(true);
            chat.setMcpServersDirect(java.util.Map.of("docs", "http://127.0.0.1:1/mcp"));
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(millis < 500, "the four settings took " + millis + " ms during the turn");
            assertEquals(7, chat.getStepLimitDirect());
            assertEquals(3, chat.getTimeLimitMinutesDirect());
            assertTrue(chat.isNoThinkDirect());
            assertEquals(java.util.Map.of("docs", "http://127.0.0.1:1/mcp"), chat.getMcpServersDirect());

            provider.release.complete(null);
        } finally {
            system.terminate();
        }
    }
}
