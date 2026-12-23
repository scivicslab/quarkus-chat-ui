package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.action.Action;
import com.scivicslab.pojoactor.action.ActionResult;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A conversation's {@code workflowActionDispatcher} ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}): each
 * action goes through its own mailbox, so they run one at a time in the order they came, and a dispatcher that waits for
 * its conversation's reply holds up no other conversation.
 */
class WorkflowActionDispatcherTest {

    /** Records each call; a send waits until {@link #release} opens. */
    static final class Recording implements WorkflowActionDispatcher.Conversations {
        final List<String> events = new CopyOnWriteArrayList<>();
        CountDownLatch release = new CountDownLatch(0);
        long sendMillis;

        @Override
        public String ask(String chat, String prompt, String waiter) {
            events.add("start " + chat + " " + prompt + " by " + waiter);
            try {
                if (sendMillis > 0) Thread.sleep(sendMillis);
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            events.add("end " + prompt);
            return "reply to " + prompt;
        }

        @Override
        public String ask(String chat, String prompt, String waiter, String image) {
            events.add("image " + image);
            return ask(chat, prompt, waiter);
        }

        @Override
        public String askWorker(String chat, String worker, String prompt, String waiter, String image) {
            events.add("image " + image);
            return askWorker(chat, worker, prompt, waiter);
        }

        @Override
        public String askWorker(String chat, String worker, String prompt, String waiter) {
            events.add("to " + chat + " " + worker + " " + prompt + " by " + waiter);
            return "reply";
        }

        @Override
        public String addWorker(String chat, String provider, String model) {
            events.add("add " + chat + " " + provider + " " + model);
            return "p/chat-9";
        }

        @Override
        public String removeWorker(String chat, String worker) {
            if ("missing".equals(worker)) throw new IllegalStateException("refused — not a worker");
            events.add("remove " + chat + " " + worker);
            return "ok: removed";
        }
    }

    private final IIActorSystem system = new IIActorSystem("dispatcher-test");

    private WorkflowActionDispatcherIIAR dispatcher(String chat, Recording conversations) {
        String name = chat + WorkflowActionDispatcher.SUFFIX;
        WorkflowActionDispatcherIIAR ref = new WorkflowActionDispatcherIIAR(name,
                new WorkflowActionDispatcher(chat, name, conversations), system);
        system.addIIActor(ref);
        return ref;
    }

    @AfterEach
    void close() {
        system.terminate();
    }

    @Test
    void eachActionActsForItsOwnConversationInItsOwnName() {
        Recording r = new Recording();
        WorkflowActionDispatcherIIAR d = dispatcher("p/chat-a", r);

        assertEquals("reply to hi", d.callByActionName("send", "{\"prompt\":\"hi\"}").getResult());
        assertEquals("reply", d.callByActionName("sendTo", "{\"worker\":\"w\",\"prompt\":\"yo\"}").getResult());
        assertEquals("p/chat-9", d.callByActionName("addWorker", "{\"provider\":\"claude\",\"model\":\"\"}").getResult());
        assertTrue(d.callByActionName("removeWorker", "{\"worker\":\"p/chat-9\"}").isSuccess());
        ActionResult refused = d.callByActionName("removeWorker", "{\"worker\":\"missing\"}");
        assertFalse(refused.isSuccess());
        assertTrue(refused.getResult().contains("not a worker"), refused.getResult());

        assertEquals(List.of(
                "start p/chat-a hi by p/chat-a.workflowActionDispatcher", "end hi",
                "to p/chat-a w yo by p/chat-a.workflowActionDispatcher",
                "add p/chat-a claude ",
                "remove p/chat-a p/chat-9"), r.events);
    }

    @Test
    void actionsCalledAtOnceRunOneAfterAnotherThroughItsMailbox() throws Exception {
        Recording r = new Recording();
        r.sendMillis = 200;
        WorkflowActionDispatcherIIAR d = dispatcher("p/chat-a", r);

        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = callers.submit(() -> d.callByActionName("send", "{\"prompt\":\"one\"}"));
            Thread.sleep(50);
            var second = callers.submit(() -> d.callByActionName("send", "{\"prompt\":\"two\"}"));
            assertTrue(first.get(5, TimeUnit.SECONDS).isSuccess());
            assertTrue(second.get(5, TimeUnit.SECONDS).isSuccess());
        }
        assertEquals(List.of("start p/chat-a one by p/chat-a.workflowActionDispatcher", "end one",
                "start p/chat-a two by p/chat-a.workflowActionDispatcher", "end two"), r.events);
    }

    @Test
    void aDispatcherWaitingForItsConversationHoldsUpNoOtherConversation() throws Exception {
        Recording a = new Recording();
        a.release = new CountDownLatch(1);
        Recording b = new Recording();
        WorkflowActionDispatcherIIAR da = dispatcher("p/chat-a", a);
        WorkflowActionDispatcherIIAR db = dispatcher("q/chat-b", b);

        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var waiting = callers.submit(() -> da.callByActionName("send", "{\"prompt\":\"slow\"}"));
            Thread.sleep(50);
            long t0 = System.nanoTime();
            ActionResult other = CompletableFuture.supplyAsync(
                    () -> db.callByActionName("send", "{\"prompt\":\"quick\"}"), callers).get(2, TimeUnit.SECONDS);
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(other.isSuccess());
            assertTrue(millis < 1000, "took " + millis + " ms");
            assertFalse(waiting.isDone());
            a.release.countDown();
            assertTrue(waiting.get(5, TimeUnit.SECONDS).isSuccess());
        }
    }

    @Test
    void itsActionsAreMarkedOrchestratesSoAStepWithNoExecutionWaitsOnAVirtualThread() throws Exception {
        for (String name : new String[] {"send", "sendTo", "addWorker", "removeWorker"}) {
            Action a = WorkflowActionDispatcherIIAR.class.getMethod(name, String.class).getAnnotation(Action.class);
            assertTrue(a != null && a.orchestrates(), name);
        }
    }

    /** ImageReviewLoop_261223_oo01: an image named but not there yet fails the send rather than sending the text alone. */
    @Test
    void anImageGoesWithThePromptAndABlankOneFailsTheSend() {
        Recording r = new Recording();
        WorkflowActionDispatcherIIAR d = dispatcher("p/chat-a", r);

        assertEquals("reply to hi", d.callByActionName("send", "{\"prompt\":\"hi\",\"image\":\"/i/a.png\"}").getResult());
        assertEquals("reply", d.callByActionName("sendTo",
                "{\"worker\":\"w\",\"prompt\":\"yo\",\"image\":\"/i/b.png\"}").getResult());
        ActionResult blank = d.callByActionName("send", "{\"prompt\":\"hi\",\"image\":\"\"}");
        assertFalse(blank.isSuccess());
        assertTrue(blank.getResult().contains("no image"), blank.getResult());

        String me = " by p/chat-a.workflowActionDispatcher";
        assertEquals(List.of("image /i/a.png", "start p/chat-a hi" + me, "end hi",
                "image /i/b.png", "to p/chat-a w yo" + me), r.events);
    }
}
