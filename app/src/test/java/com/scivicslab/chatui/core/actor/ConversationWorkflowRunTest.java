package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.action.Action;
import com.scivicslab.pojoactor.action.ActionResult;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static com.scivicslab.chatui.core.actor.ConversationWorkflow.Status.DONE;
import static com.scivicslab.chatui.core.actor.ConversationWorkflow.Status.FAILED;
import static com.scivicslab.chatui.core.actor.ConversationWorkflow.Status.WAITING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Running the lined-up prompts ({@code ConversationWorkflowPanel_261215_oo01}): each prompt goes to the
 * conversation only after the previous one's reply came back, from a runner that is a child of the
 * conversation's actor.
 */
class ConversationWorkflowRunTest {

    /** Stands in for the real {@code chats}: records when each ask begins and ends. */
    static final class FakeChats {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> waiters = new CopyOnWriteArrayList<>();
        String failOn;
    }

    static final class FakeChatsIIAR extends IIActorRef<FakeChats> {
        FakeChatsIIAR(FakeChats c, IIActorSystem s) { super("chats", c, s); }

        @Action("ask")
        public ActionResult ask(String args) {
            JSONObject a = new JSONObject(args);
            String prompt = a.getString("prompt");
            object.waiters.add(a.getString("waiter"));
            object.events.add("start " + prompt);
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            object.events.add("end " + prompt);
            if (prompt.equals(object.failOn)) return new ActionResult(false, "no reply");
            return new ActionResult(true, "reply to " + prompt);
        }
    }

    /** Stands in for the conversation's own actor, the runner's parent. */
    static final class FakeSquadIIAR extends IIActorRef<Object> {
        FakeSquadIIAR(IIActorSystem s) { super("chat-a", new Object(), s); }
    }

    private final IIActorSystem system = new IIActorSystem("conversation-workflow-test");

    /** The Workflow's own actor, as chat-ui makes it at start-up. */
    private ActorRef<ConversationWorkflow> workflows() {
        ActorRef<ConversationWorkflow> ref = system.actorOf("conversation-workflows", new ConversationWorkflow(system));
        ref.tell(w -> w.setSelf(ref));
        return ref;
    }

    private static List<ConversationWorkflow.Status> statuses(ActorRef<ConversationWorkflow> wf) throws Exception {
        return wf.ask(w -> w.snapshot("chat-a").orElseThrow().statuses()).get(5, TimeUnit.SECONDS);
    }

    private static CompletableFuture<String> start(ActorRef<ConversationWorkflow> wf, List<String> prompts) throws Exception {
        return wf.ask(w -> w.start("chat-a", prompts)).get(5, TimeUnit.SECONDS);
    }

    @AfterEach
    void close() {
        system.terminate();
    }

    @Test
    void promptsGoOneAfterAnotherEachAfterThePreviousReply() throws Exception {
        FakeChats chats = new FakeChats();
        system.addIIActor(new FakeChatsIIAR(chats, system));
        FakeSquadIIAR squad = new FakeSquadIIAR(system);
        system.addIIActor(squad);

        ActorRef<ConversationWorkflow> wf = workflows();
        start(wf, List.of("one", "two ${x}", "three")).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start one", "end one", "start two ${x}", "end two ${x}", "start three", "end three"),
                chats.events);
        assertEquals(List.of(DONE, DONE, DONE), statuses(wf));
        assertEquals(List.of("chat-a.workflow", "chat-a.workflow", "chat-a.workflow"), chats.waiters);
        assertTrue(squad.getNamesOfChildren().contains("chat-a.workflow"));
        assertEquals("chat-a", system.getIIActor("chat-a.workflow").getParentName());

        // A second run reuses the same child.
        start(wf, List.of("four")).get(10, TimeUnit.SECONDS);
        assertEquals(List.of(DONE), statuses(wf));
    }

    @Test
    void aFailedPromptStopsTheRunAndLeavesTheRestWaiting() throws Exception {
        FakeChats chats = new FakeChats();
        chats.failOn = "two";
        system.addIIActor(new FakeChatsIIAR(chats, system));
        system.addIIActor(new FakeSquadIIAR(system));

        ActorRef<ConversationWorkflow> wf = workflows();
        start(wf, List.of("one", "two", "three")).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start one", "end one", "start two", "end two"), chats.events);
        assertEquals(List.of(DONE, FAILED, WAITING), statuses(wf));
    }

    @Test
    void aSecondRunIsRefusedWhileOneIsGoing() throws Exception {
        FakeChats chats = new FakeChats();
        system.addIIActor(new FakeChatsIIAR(chats, system));
        system.addIIActor(new FakeSquadIIAR(system));

        ActorRef<ConversationWorkflow> wf = workflows();
        CompletableFuture<String> first = start(wf, List.of("one", "two"));
        ExecutionException refused = assertThrows(ExecutionException.class,
                () -> wf.ask(w -> w.start("chat-a", List.of("x"))).get(5, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, refused.getCause());
        first.get(10, TimeUnit.SECONDS);
    }
}
