package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.action.Action;
import com.scivicslab.pojoactor.action.ActionResult;
import com.scivicslab.pojoactor.core.ManagedThreadPool;
import com.scivicslab.turingworkflow.workflow.IIActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The workflow actions {@code chats.ask} and {@code chats.askAll} wait for a conversation's whole turn, so the thread they wait on
 * matters: a {@code ManagedThreadPool} real thread held for minutes is a thread the other jobs cannot use, a virtual thread is not.
 * The Interpreter runs a step on its own mailbox's virtual thread only when the action says {@code orchestrates = true};
 * a step with no {@code execution:} and no such mark runs on a pool real thread.
 *
 * <p>The two probe actors below wait the way {@code ChatsIIAR.ask} does ({@code askNow(...).get()}) and record the thread
 * they wait on; they differ only in the mark. The last test pins the mark on the real actions.</p>
 */
class ChatsWaitOnAVirtualThreadTest {

    /** What the waiting action saw of its own thread. */
    record Seen(boolean virtualThread, boolean poolRealThread) { }

    static final AtomicReference<Seen> SEEN = new AtomicReference<>();

    /** The waiting, with no mark: the Interpreter runs it as a POOL step. */
    public static class WaitsUnmarked extends IIActorRef<Object> {
        private final IIActorSystem sys;
        public WaitsUnmarked(String name, IIActorSystem system) { super(name, new Object(), system); this.sys = system; }

        @Action("wait")
        public ActionResult waitForTheTurn(String args) { return probe(this, sys); }
    }

    /** The same waiting, marked as the real {@code chats.ask} is. */
    public static class WaitsMarked extends IIActorRef<Object> {
        private final IIActorSystem sys;
        public WaitsMarked(String name, IIActorSystem system) { super(name, new Object(), system); this.sys = system; }

        @Action(value = "wait", orchestrates = true)
        public ActionResult waitForTheTurn(String args) { return probe(this, sys); }
    }

    private static ActionResult probe(IIActorRef<Object> self, IIActorSystem system) {
        ManagedThreadPool pool = (ManagedThreadPool) system.getManagedThreadPool();
        SEEN.set(new Seen(Thread.currentThread().isVirtual(), pool.ownsCurrentThread()));
        try {
            // As ChatsIIAR.ask waits for the conversation's reply: the call runs on its own virtual thread, this one waits.
            return new ActionResult(true, self.askNow(o -> "the reply").get(10, TimeUnit.SECONDS));
        } catch (Exception e) {
            return new ActionResult(false, String.valueOf(e));
        }
    }

    private static final String DIRECT_PROBE = """
            name: probe
            steps:
              - states: ["0", "1"]
                actions:
                  - actor: probe
                    method: wait
              - states: ["1", "end"]
                actions:
                  - {actor: this, method: finish, arguments: ["done"], execution: direct}
            """;

    private static Seen runStepOn(String actor) throws Exception {
        return runStepOn(actor, DIRECT_PROBE, false);
    }

    /**
     * Runs {@code yaml}. With {@code onMailbox} it runs as the job does ({@code Project.run}): {@code runUntilEnd} inside one
     * message of the runner actor, so on the runner's mailbox virtual thread; otherwise on a bypass virtual thread.
     */
    private static Seen runStepOn(String actor, String yaml, boolean onMailbox) throws Exception {
        IIActorSystem system = new IIActorSystem("chats-wait-" + actor);
        try {
            PlanRunner runner = new PlanRunner("plan", system);
            PlanRunnerIIAR iiar = new PlanRunnerIIAR("plan", runner, system);
            system.addIIActor(iiar);
            runner.setSelfActorRef(iiar);
            system.addIIActor(actor.equals("marked") ? new WaitsMarked("probe", system) : new WaitsUnmarked("probe", system));
            CompletableFuture<String> done = new CompletableFuture<>();
            runner.setDone(done);
            SEEN.set(null);
            java.util.function.Consumer<PlanRunner> work = r -> {
                r.reset();
                try {
                    r.readYaml(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                r.runUntilEnd();
            };
            (onMailbox ? iiar.tell(i -> work.accept((PlanRunner) i)) : iiar.tellNow(i -> work.accept((PlanRunner) i)))
                    .get(20, TimeUnit.SECONDS);
            return SEEN.get();
        } finally {
            system.terminate();
        }
    }

    @Test
    void anActionWithNoMarkWaitsOnAPoolRealThread() throws Exception {
        Seen seen = runStepOn("unmarked");
        assertTrue(seen.poolRealThread(), "an unmarked step runs on a ManagedThreadPool real thread: " + seen);
        assertFalse(seen.virtualThread(), seen.toString());
    }

    @Test
    void anActionMarkedOrchestratesWaitsOnAVirtualThread() throws Exception {
        Seen seen = runStepOn("marked");
        assertTrue(seen.virtualThread(), "a marked step runs on the interpreter's virtual thread: " + seen);
        assertFalse(seen.poolRealThread(), seen.toString());
    }

    private static String parentCalling(String execution) {
        return """
                name: parent
                steps:
                  - states: ["0", "1"]
                    actions:
                      - actor: this
                        method: call
                        arguments: ["probe-child.yaml"]%s
                  - states: ["1", "end"]
                    actions:
                      - {actor: this, method: finish, arguments: ["done"], execution: direct}
                """.formatted(execution);
    }

    @Test
    void aThisCallStepWithNoExecutionRunsTheChildOnAPoolRealThread() throws Exception {
        Seen seen = runStepOn("marked", parentCalling(""), true);
        assertTrue(seen.poolRealThread(), "the child runs on the thread that called it, a pool real thread: " + seen);
        assertFalse(seen.virtualThread(), seen.toString());
    }

    @Test
    void aThisCallStepWithExecutionDirectRunsTheChildOnAVirtualThread() throws Exception {
        Seen seen = runStepOn("marked", parentCalling("\n        execution: direct"), true);
        assertTrue(seen.virtualThread(), "the child waits on a virtual thread: " + seen);
        assertFalse(seen.poolRealThread(), seen.toString());
    }

    @Test
    void chatsAskAndAskAllAreMarkedSoTheyWaitOnAVirtualThread() throws Exception {
        for (String name : new String[] {"ask", "askAll", "askWorker", "addWorker", "removeWorker"}) {
            Action a = ChatsIIAR.class.getMethod(name, String.class).getAnnotation(Action.class);
            assertEquals(name, a.value());
            assertTrue(a.orchestrates(), "chats." + name + " waits for a whole turn; without orchestrates = true it holds a pool real thread");
        }
    }
}
