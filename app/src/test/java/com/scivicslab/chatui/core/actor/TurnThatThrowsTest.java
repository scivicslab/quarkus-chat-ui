package com.scivicslab.chatui.core.actor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.scivicslab.chatui.core.iolog.IoLogStore;
import com.scivicslab.chatui.core.iolog.IoLogView;
import com.scivicslab.chatui.core.iolog.SessionEntries;
import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.chatui.testing.Waits;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A turn that throws, as it starts or while it runs, does not leave its conversation answering for ever. The queue's
 * dispatch runs inside a {@code tell}, which drops an exception without a word; before this, such a turn left
 * {@code busy} set with no thread running it, so the conversation could neither answer nor be deleted, and its request,
 * never recorded as started, ran again (and stuck again) at every restart. Now the turn ends as a failed one: the
 * conversation is free, the asker is told why, and the request is not put back after a restart.
 */
class TurnThatThrowsTest {

    private static final String REQUEST = "project1/chat-01:s1:t1:r1";

    /** Says one thing per prompt and counts the prompts. */
    private static class Scripted implements LlmProvider {
        final List<String> prompts = new java.util.concurrent.CopyOnWriteArrayList<>();
        @Override public String id() { return "fake"; }
        @Override public String displayName() { return "Fake"; }
        @Override public List<ModelEntry> getAvailableModels() { return List.of(); }
        @Override public String getCurrentModel() { return "m"; }
        @Override public void setModel(String m) { }
        @Override public void cancel() { }
        @Override public void sendPrompt(String prompt, String m, Consumer<ChatEvent> emitter, ProviderContext ctx) {
            prompts.add(prompt);
            emitter.accept(ChatEvent.delta("done"));
            emitter.accept(ChatEvent.result(null, 0, 0));
        }
    }

    private static ChatSessionIIAR chat(IIActorSystem system, String chatId, LlmProvider provider, SessionEntries entries) {
        String name = "project1/chat-" + chatId;
        ChatSessionIIAR iiar = new ChatSessionIIAR(name + ".chat", provider, Optional.empty(), null, system);
        system.addIIActor(iiar);
        ActorRef<LlmProvider> providerRef = iiar.<LlmProvider>createChild(iiar.getName() + ".provider", provider);
        iiar.tellNow(a -> {
            ChatSession c = (ChatSession) a;
            c.setProviderName(providerRef.getName());
            c.setChatIdentity("project1", chatId);
            c.recordsTo(entries);
        }).join();
        ActorRef<PromptQueue> queue = iiar.createChild(name + ".queue", new PromptQueue());
        queue.tellNow(q -> {
            q.setSelf(queue);
            q.setLogging(system, name + ".log");
            q.recordsTo(entries, name);
        }).join();
        return iiar;
    }

    @Test
    void aRequestWhoseTurnThrowsAsItStartsEndsAsFailedAndIsNotPutBackAfterARestart(@TempDir Path dir) throws Exception {
        IoLogStore log = new IoLogStore();
        log.useDatabaseAt(dir.resolve("throws").toString());
        IoLogView view = IoLogView.over(log);
        try {
            IIActorSystem before = new IIActorSystem("throws-before");
            Scripted provider = new Scripted();
            ChatSessionIIAR two = chat(before, "02", provider, SessionEntries.ofConversation(log, view, "project1/chat-02"));
            ActorRef<PromptQueue> queue = before.getActor("project1/chat-02.queue");
            // The screen's emitter breaks when the turn shows its ids: start() throws after the question is recorded,
            // as the turn of project5/chat-48 on 28012 did.
            Consumer<ChatEvent> breaksAtTheTurn = e -> {
                if ("turn".equals(e.type())) throw new IllegalStateException("broken as the turn starts");
            };
            CompletableFuture<TurnReply> done = new CompletableFuture<>();
            queue.tell(q -> q.enqueue("please report", null, "queue", breaksAtTheTurn, two.asChatSessionRef(),
                    ChatSession.ASK_CHAT_SOURCE_PREFIX + "project1/chat-01", null, done, false, true, List.of(),
                    REQUEST, false));

            TurnReply reply = done.get(10, TimeUnit.SECONDS);
            assertNotNull(reply.ending(), "the asker is told why: " + reply);
            assertTrue(reply.ending().contains("its turn failed") && reply.ending().contains("broken as the turn starts"),
                    "the asker is told why: " + reply);
            Waits.until(20, 10_000, () -> !two.isBusyDirect());
            assertFalse(two.isBusyDirect(), "the conversation is no longer answering");
            assertTrue(provider.prompts.isEmpty(), "the model was never asked: " + provider.prompts);
            before.terminate();

            IIActorSystem after = new IIActorSystem("throws-after");
            Scripted again = new Scripted();
            ChatSessionIIAR twoAgain = chat(after, "02", again, SessionEntries.ofConversation(log, view, "project1/chat-02"));
            ActorRef<PromptQueue> queueAgain = after.getActor("project1/chat-02.queue");
            queueAgain.tell(q -> q.restore(twoAgain.asChatSessionRef(), e -> { })).get(5, TimeUnit.SECONDS);
            assertEquals(List.of(), queueAgain.ask(PromptQueue::snapshot).get(5, TimeUnit.SECONDS), "nothing put back");
            assertFalse(twoAgain.isBusyDirect(), "no turn started for it after the restart");
            assertTrue(again.prompts.isEmpty(), "the request did not run again: " + again.prompts);
            after.terminate();
        } finally {
            if (log.store() != null) log.store().close();
        }
    }
}
