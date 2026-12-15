package com.scivicslab.chatui.core.actor;

import com.scivicslab.turingworkflow.workflow.IIActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Running the lined-up steps ({@code ConversationWorkflowPanel_261215_oo01},
 * {@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}). Each conversation has two children of its own: the
 * {@code workflowInterpreter}, which only moves from state to state, and the {@code workflowActionDispatcher}, which
 * does the actions. A step whose actions all succeed goes where it says; one whose action fails skips the rest and goes
 * to the next step. The current state is the interpreter's own, read while it runs; it ends at {@code end}.
 */
class ConversationWorkflowRunTest {

    /** Stands in for the conversations the dispatcher talks to: records what each action did. */
    static final class FakeConversations implements WorkflowActionDispatcher.Conversations {
        final IIActorSystem system;
        final String chat;
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> waiters = new CopyOnWriteArrayList<>();
        /** The current step the run showed at each send. */
        final List<String> seen = new CopyOnWriteArrayList<>();
        String failOn;
        /** Fails the ask of {@link #failRepeated} from this try on; 0 for never. */
        int failAfter;
        String failRepeated;
        int asked;
        long sendMillis = 100;

        FakeConversations(IIActorSystem system, String chat) {
            this.system = system;
            this.chat = chat;
        }

        /** Stands for a conversation's turn, which takes time. */
        private static void sleep(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
        }

        private void see() {
            seen.add(ConversationWorkflow.snapshot(system, chat).map(ConversationWorkflow.Snapshot::current).orElse("none"));
        }

        @Override
        public String ask(String to, String prompt, String waiter) {
            waiters.add(waiter);
            see();
            events.add("start " + to + " " + prompt);
            sleep(sendMillis);
            events.add("end " + to + " " + prompt);
            if (prompt.equals(failOn)) throw new IllegalStateException("no reply");
            if (prompt.equals(failRepeated) && failAfter > 0 && ++asked >= failAfter) throw new IllegalStateException("no reply");
            return "reply to " + prompt;
        }

        @Override
        public String askWorker(String from, String worker, String prompt, String waiter) {
            see();
            events.add("to " + worker + " " + prompt);
            return "reply";
        }

        @Override
        public String addWorker(String from, String provider, String model) {
            events.add("add");
            return "p/chat-9";
        }

        @Override
        public String removeWorker(String from, String worker) {
            events.add("remove " + worker);
            return "removed";
        }
    }

    /** Stands in for the conversation's own actor, the parent of both. */
    static final class FakeSquadIIAR extends IIActorRef<Object> {
        FakeSquadIIAR(String name, IIActorSystem s) { super(name, new Object(), s); }
    }

    private final IIActorSystem system = new IIActorSystem("conversation-workflow-test");

    /** A conversation with its two workflow children, as chat-ui builds it. */
    private FakeConversations conversation(String chat) {
        system.addIIActor(new FakeSquadIIAR(chat, system));
        FakeConversations conversations = new FakeConversations(system, chat);
        ConversationWorkflow.attach(system, chat, conversations);
        return conversations;
    }

    private String current(String chat) {
        return ConversationWorkflow.snapshot(system, chat).orElseThrow().current();
    }

    private CompletableFuture<String> start(String chat, List<String> prompts) {
        return ConversationWorkflow.start(system, chat, prompts.stream().map(WorkflowStep::send).toList());
    }

    @AfterEach
    void close() {
        system.terminate();
    }

    @Test
    void theTwoChildrenAreTheConversationsAndPromptsGoOneAfterAnother() throws Exception {
        FakeConversations c = conversation("p/chat-a");
        assertEquals("p/chat-a", system.getIIActor("p/chat-a.workflowInterpreter").getParentName());
        assertEquals("p/chat-a", system.getIIActor("p/chat-a.workflowActionDispatcher").getParentName());
        assertTrue(system.getIIActor("p/chat-a").getNamesOfChildren()
                .containsAll(List.of("p/chat-a.workflowInterpreter", "p/chat-a.workflowActionDispatcher")));
        assertTrue(ConversationWorkflow.snapshot(system, "p/chat-a").isEmpty());

        start("p/chat-a", List.of("one", "two ${x}", "three")).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start p/chat-a one", "end p/chat-a one", "start p/chat-a two ${x}", "end p/chat-a two ${x}",
                "start p/chat-a three", "end p/chat-a three"), c.events);
        // Read from the interpreter while it was in each step.
        assertEquals(List.of("1", "2", "3"), c.seen);
        assertEquals("end", current("p/chat-a"));
        // The dispatcher sends in its own name.
        assertEquals(List.of("p/chat-a.workflowActionDispatcher", "p/chat-a.workflowActionDispatcher",
                "p/chat-a.workflowActionDispatcher"), c.waiters);

        // A second run uses the same two children.
        start("p/chat-a", List.of("four")).get(10, TimeUnit.SECONDS);
        assertEquals(List.of("1", "2", "3", "1"), c.seen);
        assertEquals("end", current("p/chat-a"));
    }

    @Test
    void twoConversationsRunAtTheSameTimeEachInItsOwnState() throws Exception {
        FakeConversations a = conversation("p/chat-a");
        FakeConversations b = conversation("p/chat-b");
        a.sendMillis = 400;
        b.sendMillis = 400;

        long t0 = System.nanoTime();
        CompletableFuture<String> runA = start("p/chat-a", List.of("a1", "a2"));
        CompletableFuture<String> runB = ConversationWorkflow.start(system, "p/chat-b",
                List.of(WorkflowStep.send("b1"), WorkflowStep.send("b2"), WorkflowStep.send("b3")));
        runA.get(10, TimeUnit.SECONDS);
        runB.get(10, TimeUnit.SECONDS);
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        assertEquals(List.of("start p/chat-a a1", "end p/chat-a a1", "start p/chat-a a2", "end p/chat-a a2"), a.events);
        assertEquals(List.of("start p/chat-b b1", "end p/chat-b b1", "start p/chat-b b2", "end p/chat-b b2",
                "start p/chat-b b3", "end p/chat-b b3"), b.events);
        assertEquals(List.of("1", "2"), a.seen);
        assertEquals(List.of("1", "2", "3"), b.seen);
        assertEquals("end", current("p/chat-a"));
        assertEquals("end", current("p/chat-b"));
        // Together they take about as long as the longer one (3 x 400 ms), not the sum (5 x 400 ms).
        assertTrue(millis < 1900, "took " + millis + " ms");
    }

    @Test
    void removingTheConversationRemovesBothChildren() {
        conversation("p/chat-a");
        system.removeActorRecursively("p/chat-a");
        assertNull(system.getIIActor("p/chat-a.workflowInterpreter"));
        assertNull(system.getIIActor("p/chat-a.workflowActionDispatcher"));
        assertThrows(IllegalStateException.class, () -> start("p/chat-a", List.of("x")));
    }

    @Test
    void aFailedStepGoesOnToTheNextStep() throws Exception {
        FakeConversations c = conversation("p/chat-a");
        c.failOn = "two";
        start("p/chat-a", List.of("one", "two", "three")).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start p/chat-a one", "end p/chat-a one", "start p/chat-a two", "end p/chat-a two",
                "start p/chat-a three", "end p/chat-a three"), c.events);
        assertEquals(List.of("1", "2", "3"), c.seen);
        assertEquals("end", current("p/chat-a"));
    }

    @Test
    void aStepThatSucceedsGoesWhereItSays() throws Exception {
        FakeConversations c = conversation("p/chat-a");
        ConversationWorkflow.start(system, "p/chat-a", List.of(
                new WorkflowStep("send", "", "", "", "one", "3"),
                WorkflowStep.send("skipped"),
                new WorkflowStep("send", "", "", "", "three", "end"),
                WorkflowStep.send("never"))).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start p/chat-a one", "end p/chat-a one", "start p/chat-a three", "end p/chat-a three"),
                c.events);
        assertEquals(List.of("1", "3"), c.seen);
        assertEquals("end", current("p/chat-a"));
    }

    @Test
    void aStepNamingAnEarlierStepLoopsUntilItFails() throws Exception {
        FakeConversations c = conversation("p/chat-a");
        c.failAfter = 3;
        c.failRepeated = "again";
        ConversationWorkflow.start(system, "p/chat-a", List.of(
                new WorkflowStep("send", "", "", "", "again", "1"),
                WorkflowStep.send("after"))).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start p/chat-a again", "end p/chat-a again", "start p/chat-a again", "end p/chat-a again",
                "start p/chat-a again", "end p/chat-a again", "start p/chat-a after", "end p/chat-a after"), c.events);
        assertEquals(List.of("1", "1", "1", "2"), c.seen);
        assertEquals("end", current("p/chat-a"));
    }

    @Test
    void aWorkerAddedByAStepIsTheOneTheLaterStepsName() throws Exception {
        FakeConversations c = conversation("p/chat-a");
        ConversationWorkflow.start(system, "p/chat-a", List.of(
                new WorkflowStep("addWorker", "w1", "", "", "", ""),
                new WorkflowStep("sendTo", "w1", "", "", "hi", ""),
                new WorkflowStep("removeWorker", "w1", "", "", "", ""))).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("add", "to p/chat-9 hi", "remove p/chat-9"), c.events);
        assertEquals("end", current("p/chat-a"));
    }

    @Test
    void aStepRunsItsActionsInOrder() throws Exception {
        FakeConversations c = conversation("p/chat-a");
        ConversationWorkflow.start(system, "p/chat-a", List.of(new WorkflowStep(List.of(
                new WorkflowAction("addWorker", "w1", "", "", ""),
                new WorkflowAction("sendTo", "w1", "", "", "hi"),
                new WorkflowAction("removeWorker", "w1", "", "", "")), ""))).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("add", "to p/chat-9 hi", "remove p/chat-9"), c.events);
        assertEquals(List.of("1"), c.seen);
        assertEquals("end", current("p/chat-a"));
    }

    @Test
    void anActionThatFailsSkipsTheRestOfItsStepAndGoesToTheNextStep() throws Exception {
        FakeConversations c = conversation("p/chat-a");
        c.failOn = "bad";
        ConversationWorkflow.start(system, "p/chat-a", List.of(
                new WorkflowStep(List.of(WorkflowAction.send("one"), WorkflowAction.send("bad"),
                        WorkflowAction.send("unsent")), "end"),
                WorkflowStep.send("two"))).get(10, TimeUnit.SECONDS);

        assertEquals(List.of("start p/chat-a one", "end p/chat-a one", "start p/chat-a bad", "end p/chat-a bad",
                "start p/chat-a two", "end p/chat-a two"), c.events);
        assertEquals(List.of("1", "1", "2"), c.seen);
        assertEquals("end", current("p/chat-a"));
    }

    @Test
    void aSecondRunIsRefusedWhileOneIsGoing() throws Exception {
        conversation("p/chat-a");
        CompletableFuture<String> first = start("p/chat-a", List.of("one", "two"));
        assertTrue(ConversationWorkflow.snapshot(system, "p/chat-a").orElseThrow().running());
        assertThrows(IllegalStateException.class, () -> start("p/chat-a", List.of("x")));
        first.get(10, TimeUnit.SECONDS);
        assertEquals(false, ConversationWorkflow.snapshot(system, "p/chat-a").orElseThrow().running());
    }
}
