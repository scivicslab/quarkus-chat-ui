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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Running the lined-up rows ({@code ConversationWorkflowPanel_261215_oo01},
 * {@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}): each row is a state whose actions run in order, from a
 * runner that is a child of the conversation's actor; a row whose actions all succeed goes where it says, one whose
 * action fails skips the rest and goes to the next row. The run shows the state it is in, ending at {@code end}.
 */
class ConversationWorkflowRunTest {

    /** Stands in for the real {@code chats}: records when each ask begins and ends. */
    static final class FakeChats {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> waiters = new CopyOnWriteArrayList<>();
        String failOn;
        /** Fails the ask of {@link #failRepeated} from this try on; 0 for never. */
        int failAfter;
        String failRepeated;
        int asked;
        /** The Workflow's actor, asked for the current state each time a conversation is sent to. */
        ActorRef<ConversationWorkflow> wf;
        /** The current state the run showed at each send. */
        final List<String> seen = new CopyOnWriteArrayList<>();

        void see() {
            if (wf == null) return;
            try {
                seen.add(wf.ask(w -> w.snapshot("chat-a").map(ConversationWorkflow.Snapshot::current).orElse(""))
                        .get(5, TimeUnit.SECONDS));
            } catch (Exception e) {
                seen.add("error " + e);
            }
        }
    }

    static final class FakeChatsIIAR extends IIActorRef<FakeChats> {
        FakeChatsIIAR(FakeChats c, IIActorSystem s) { super("chats", c, s); }

        @Action("addWorker")
        public ActionResult addWorker(String args) {
            object.events.add("add");
            return new ActionResult(true, "p/chat-9");
        }

        @Action("askWorker")
        public ActionResult askWorker(String args) {
            JSONObject a = new JSONObject(args);
            object.see();
            object.events.add("to " + a.getString("worker") + " " + a.getString("prompt"));
            return new ActionResult(true, "reply");
        }

        @Action("removeWorker")
        public ActionResult removeWorker(String args) {
            JSONObject a = new JSONObject(args);
            object.events.add("remove " + a.getString("worker"));
            return new ActionResult(true, "removed");
        }

        @Action("ask")
        public ActionResult ask(String args) {
            JSONObject a = new JSONObject(args);
            String prompt = a.getString("prompt");
            object.waiters.add(a.getString("waiter"));
            object.see();
            object.events.add("start " + prompt);
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            object.events.add("end " + prompt);
            if (prompt.equals(object.failOn)) return new ActionResult(false, "no reply");
            if (prompt.equals(object.failRepeated) && object.failAfter > 0 && ++object.asked >= object.failAfter) return new ActionResult(false, "no reply");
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

    /** Where the finished run is. */
    private static String current(ActorRef<ConversationWorkflow> wf) throws Exception {
        return wf.ask(w -> w.snapshot("chat-a").orElseThrow().current()).get(5, TimeUnit.SECONDS);
    }

    /** The Workflow's actor, with {@code chats} asking it for the current state at each send. */
    private ActorRef<ConversationWorkflow> workflows(FakeChats chats) {
        ActorRef<ConversationWorkflow> wf = workflows();
        chats.wf = wf;
        return wf;
    }

    private static CompletableFuture<String> start(ActorRef<ConversationWorkflow> wf, List<String> prompts) throws Exception {
        return startRows(wf, prompts.stream().map(WorkflowRow::send).toList());
    }

    private static CompletableFuture<String> startRows(ActorRef<ConversationWorkflow> wf, List<WorkflowRow> rows) throws Exception {
        return wf.ask(w -> w.start("chat-a", rows)).get(5, TimeUnit.SECONDS);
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

        ActorRef<ConversationWorkflow> wf = workflows(chats);
        start(wf, List.of("one", "two ${x}", "three")).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start one", "end one", "start two ${x}", "end two ${x}", "start three", "end three"),
                chats.events);
        assertEquals(List.of("1", "2", "3"), chats.seen);
        assertEquals("end", current(wf));
        assertEquals(List.of("chat-a.workflow", "chat-a.workflow", "chat-a.workflow"), chats.waiters);
        assertTrue(squad.getNamesOfChildren().contains("chat-a.workflow"));
        assertEquals("chat-a", system.getIIActor("chat-a.workflow").getParentName());

        // A second run reuses the same child.
        start(wf, List.of("four")).get(10, TimeUnit.SECONDS);
        assertEquals(List.of("1", "2", "3", "1"), chats.seen);
        assertEquals("end", current(wf));
    }

    @Test
    void aFailedRowGoesOnToTheNextRow() throws Exception {
        FakeChats chats = new FakeChats();
        chats.failOn = "two";
        system.addIIActor(new FakeChatsIIAR(chats, system));
        system.addIIActor(new FakeSquadIIAR(system));

        ActorRef<ConversationWorkflow> wf = workflows(chats);
        start(wf, List.of("one", "two", "three")).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start one", "end one", "start two", "end two", "start three", "end three"), chats.events);
        assertEquals(List.of("1", "2", "3"), chats.seen);
        assertEquals("end", current(wf));
    }

    @Test
    void aRowThatSucceedsGoesWhereItSays() throws Exception {
        FakeChats chats = new FakeChats();
        system.addIIActor(new FakeChatsIIAR(chats, system));
        system.addIIActor(new FakeSquadIIAR(system));

        ActorRef<ConversationWorkflow> wf = workflows(chats);
        startRows(wf, List.of(
                new WorkflowRow("send", "", "", "", "one", "3"),
                WorkflowRow.send("skipped"),
                new WorkflowRow("send", "", "", "", "three", "end"),
                WorkflowRow.send("never"))).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start one", "end one", "start three", "end three"), chats.events);
        assertEquals(List.of("1", "3"), chats.seen);
        assertEquals("end", current(wf));
    }

    @Test
    void aRowNamingAnEarlierRowLoopsUntilItFails() throws Exception {
        FakeChats chats = new FakeChats();
        chats.failAfter = 3;
        chats.failRepeated = "again";
        system.addIIActor(new FakeChatsIIAR(chats, system));
        system.addIIActor(new FakeSquadIIAR(system));

        ActorRef<ConversationWorkflow> wf = workflows(chats);
        startRows(wf, List.of(
                new WorkflowRow("send", "", "", "", "again", "1"),
                WorkflowRow.send("after"))).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start again", "end again", "start again", "end again", "start again", "end again",
                "start after", "end after"), chats.events);
        assertEquals(List.of("1", "1", "1", "2"), chats.seen);
        assertEquals("end", current(wf));
    }

    @Test
    void aWorkerAddedByARowIsTheOneTheLaterRowsName() throws Exception {
        FakeChats chats = new FakeChats();
        system.addIIActor(new FakeChatsIIAR(chats, system));
        system.addIIActor(new FakeSquadIIAR(system));

        ActorRef<ConversationWorkflow> wf = workflows();
        startRows(wf, List.of(
                new WorkflowRow("addWorker", "w1", "", "", "", ""),
                new WorkflowRow("sendTo", "w1", "", "", "hi", ""),
                new WorkflowRow("removeWorker", "w1", "", "", "", ""))).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("add", "to p/chat-9 hi", "remove p/chat-9"), chats.events);
        assertEquals("end", current(wf));
    }

    @Test
    void aRowRunsItsActionsInOrder() throws Exception {
        FakeChats chats = new FakeChats();
        system.addIIActor(new FakeChatsIIAR(chats, system));
        system.addIIActor(new FakeSquadIIAR(system));

        ActorRef<ConversationWorkflow> wf = workflows(chats);
        startRows(wf, List.of(new WorkflowRow(List.of(
                new WorkflowAction("addWorker", "w1", "", "", ""),
                new WorkflowAction("sendTo", "w1", "", "", "hi"),
                new WorkflowAction("removeWorker", "w1", "", "", "")), ""))).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("add", "to p/chat-9 hi", "remove p/chat-9"), chats.events);
        assertEquals(List.of("1"), chats.seen);
        assertEquals("end", current(wf));
    }

    @Test
    void anActionThatFailsSkipsTheRestOfItsRowAndGoesToTheNextRow() throws Exception {
        FakeChats chats = new FakeChats();
        chats.failOn = "bad";
        system.addIIActor(new FakeChatsIIAR(chats, system));
        system.addIIActor(new FakeSquadIIAR(system));

        ActorRef<ConversationWorkflow> wf = workflows(chats);
        startRows(wf, List.of(
                new WorkflowRow(List.of(WorkflowAction.send("one"), WorkflowAction.send("bad"),
                        WorkflowAction.send("unsent")), "end"),
                WorkflowRow.send("two"))).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start one", "end one", "start bad", "end bad", "start two", "end two"), chats.events);
        assertEquals(List.of("1", "1", "2"), chats.seen);
        assertEquals("end", current(wf));
    }

    @Test
    void aSecondRunIsRefusedWhileOneIsGoing() throws Exception {
        FakeChats chats = new FakeChats();
        system.addIIActor(new FakeChatsIIAR(chats, system));
        system.addIIActor(new FakeSquadIIAR(system));

        ActorRef<ConversationWorkflow> wf = workflows();
        CompletableFuture<String> first = start(wf, List.of("one", "two"));
        ExecutionException refused = assertThrows(ExecutionException.class,
                () -> wf.ask(w -> w.start("chat-a", List.of(WorkflowRow.send("x")))).get(5, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, refused.getCause());
        first.get(10, TimeUnit.SECONDS);
    }
}
