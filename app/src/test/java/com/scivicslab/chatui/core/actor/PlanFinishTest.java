package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.testing.Waits;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.scivicslab.pojoactor.core.ActorRef;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a plan hands back when it finishes on a value it built up
 * ({@code RemovingActorsFromAWorkflow_260913_oo01}).
 *
 * <p>A plan that collects things as it goes keeps them as a list — that is what {@code appendJson}
 * is for. Read back as text, a list answers the empty string, and the job reported "(plan finished
 * with no result)" for a run that had removed two actors.</p>
 */
class PlanFinishTest {

    private IIActorSystem system;
    private PlanRunner runner;
    private PlanRunnerIIAR iiar;
    /** The party told the result: an actor holding what it was told. */
    private ActorRef<List<String>> told;

    @BeforeEach
    void setUp() {
        system = new IIActorSystem("plan-finish-test");
        runner = new PlanRunner("plan", system);
        iiar = new PlanRunnerIIAR("plan", runner, system);
        system.addIIActor(iiar);
        runner.setSelfActorRef(iiar);
        told = new ActorRef<>("told", new ArrayList<>());
        runner.setFinished(result -> told.tell(l -> l.add(result)));
    }

    @AfterEach
    void tearDown() {
        system.terminate();
        told.close();
    }

    @Test
    void aListThePlanBuiltUpIsWhatItHandsBack() throws Exception {
        iiar.callByActionName("appendJson", "{\"path\":\"removed\",\"value\":\"project1/chat-junk-1\"}");
        iiar.callByActionName("appendJson", "{\"path\":\"removed\",\"value\":\"project1/chat-junk-2\"}");

        runner.finish("removed");

        assertEquals("[\"project1/chat-junk-1\",\"project1/chat-junk-2\"]", oneResult());
    }

    @Test
    void aPieceOfTextIsHandedBackAsItIs() throws Exception {
        iiar.callByActionName("putJson", "{\"path\":\"report\",\"value\":\"two actors removed\"}");

        runner.finish("report");

        assertEquals("two actors removed", oneResult());
    }

    @Test
    void nothingUnderThatNameIsSaidPlainly() throws Exception {
        runner.finish("neverWritten");

        assertEquals("(plan finished with no result)", oneResult());
    }

    /** Looks at the party told until it holds a result. */
    private String oneResult() throws Exception {
        String result = Waits.answer(5, 5_000, () -> {
            List<String> now = told.ask(l -> List.copyOf(l)).get();
            return now.isEmpty() ? null : now.get(0);
        });
        if (result == null) throw new AssertionError("the plan told no result");
        return result;
    }

    @Test
    void theResultIsToldOnceWhateverEndsThePlanAfterwards() throws Exception {
        runner.finish("neverWritten");
        runner.complete("(plan failed: late)");
        runner.reportFailure();

        assertEquals("(plan finished with no result)", oneResult());
        Waits.pause(50);
        assertEquals(1, told.ask(l -> l.size()).get());
    }

    @Test
    void aPlanThatIsToldToNobodyDoesNotThrow() {
        runner.setFinished(null);
        runner.complete("nobody waits");
    }
}
