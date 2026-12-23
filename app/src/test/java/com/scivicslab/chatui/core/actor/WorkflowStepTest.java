package com.scivicslab.chatui.core.actor;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which steps can run ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}), and the reason for one that cannot. */
class WorkflowStepTest {

    private static void refused(String reason, WorkflowStep... steps) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> WorkflowStep.check(List.of(steps)));
        System.out.println(e.getMessage());
        assertTrue(e.getMessage().contains(reason), e.getMessage());
    }

    @Test
    void stepsThatCanRun() {
        assertDoesNotThrow(() -> WorkflowStep.check(List.of(
                new WorkflowStep("addWorker", "w1", "", "", "", ""),
                new WorkflowStep("sendTo", "w1", "", "", "hi", "3"),
                new WorkflowStep("sendTo", "52", "", "", "hi", ""),
                new WorkflowStep("sendTo", "chat-52", "", "", "hi", "end"),
                new WorkflowStep("removeWorker", "project1/chat-52", "", "", "", "1"),
                WorkflowStep.send("hello"))));
    }

    @Test
    void stepsThatCannotRunSayWhich() {
        refused("no step", new WorkflowStep[0]);
        refused("step 1: unknown action 'shout'", new WorkflowStep("shout", "", "", "", "x", ""));
        refused("step 2: the prompt is empty", WorkflowStep.send("a"), WorkflowStep.send(" "));
        refused("step 1: the prompt is empty", new WorkflowStep("sendTo", "52", "", "", "", ""));
        refused("step 1: give the worker a name", new WorkflowStep("addWorker", "1w", "", "", "", ""));
        refused("step 1: name the worker", new WorkflowStep("removeWorker", "", "", "", "", ""));
        refused("neither a name an addWorker action gives", new WorkflowStep("sendTo", "w 2", "", "", "x", ""));
        refused("step 1: next step 3 is not between 1 and 2", new WorkflowStep("send", "", "", "", "x", "3"), WorkflowStep.send("b"));
        refused("step 1: next is a step number", new WorkflowStep("send", "", "", "", "x", "later"));
        refused("may not start with 'jexl:'", WorkflowStep.send("jexl:1+1"));
        refused("may not start with 'jexl:'", new WorkflowStep("addWorker", "w1", "jexl:x", "", "", ""));
        refused("step 1 has no action", new WorkflowStep(List.of(), ""));
        // WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01
        refused("step 1: say what the reply must begin with", new WorkflowStep(List.of(WorkflowAction.check(" ")), ""));
        refused("step 1: give the path of the file to read", new WorkflowStep(List.of(WorkflowAction.readList("")), ""));
        refused("step 1: onFailure step 3 is not between 1 and 2",
                new WorkflowStep(List.of(WorkflowAction.nextItem()), "", "3"), WorkflowStep.send("b"));
        refused("step 1: onFailure is a step number", new WorkflowStep(List.of(WorkflowAction.nextItem()), "", "out"));
        refused("step 1: {{dir}} is neither a parameter of the list nor {{item}}", WorkflowStep.send("put it in {{dir}}"));
        refused("may not start with 'jexl:'", new WorkflowStep(List.of(WorkflowAction.check("jexl:x")), ""));
        refused("step 2, action 2: name the worker", WorkflowStep.send("a"),
                new WorkflowStep(List.of(WorkflowAction.send("b"), new WorkflowAction("sendTo", "", "", "", "c")), ""));
    }

    @Test
    void aWorkerAddedInOneStepCanBeNamedInAnother() {
        assertDoesNotThrow(() -> WorkflowStep.check(List.of(
                new WorkflowStep(List.of(new WorkflowAction("addWorker", "w1", "", "", ""),
                        new WorkflowAction("sendTo", "w1", "", "", "hi")), ""),
                new WorkflowStep("removeWorker", "w1", "", "", "", ""))));
    }

    /** WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01. */
    @Test
    void theNewActionsAndNamesGivenAtTheStartCanRun() {
        assertDoesNotThrow(() -> WorkflowStep.check(List.of(
                new WorkflowStep(List.of(WorkflowAction.readList("{{dir}}/refs.txt")), ""),
                new WorkflowStep(List.of(WorkflowAction.nextItem()), "", "end"),
                new WorkflowStep(List.of(WorkflowAction.send("read {{item}} for {{target}}; {{ not a name }} {x}")), "2"),
                new WorkflowStep(List.of(WorkflowAction.check("COMPLETE")), "end", "1")), java.util.Set.of("dir", "target")));
    }

    /** ImageBackendComfyUi_261223_oo01: an image's path is kept under its {@code into} name, which later steps may hold. */
    @Test
    void anImageKeptIntoANameCanBeUsedByALaterStep() {
        assertDoesNotThrow(() -> WorkflowStep.check(List.of(
                new WorkflowStep(List.of(WorkflowAction.image("flux-schnell", "a red bicycle", "", "a")), ""),
                new WorkflowStep(List.of(WorkflowAction.image("flux-schnell", "a blue car", "", "b")), ""),
                new WorkflowStep(List.of(WorkflowAction.image("img2img-flux-schnell", "{{b}} next to {{a}}", "{{a}}", "c")), ""),
                WorkflowStep.send("look at {{c}}"))));
        refused("give the graph", new WorkflowStep(List.of(WorkflowAction.image("", "x", "", "a")), ""));
        refused("name the variable", new WorkflowStep(List.of(WorkflowAction.image("flux-schnell", "x", "", "")), ""));
        refused("{{z}}", new WorkflowStep(List.of(WorkflowAction.image("flux-schnell", "x", "{{z}}", "a")), ""));
    }

    /** ImageReviewLoop_261223_oo01: a reply kept under a name, an image sent with a prompt, and a bounded loop. */
    @Test
    void aReplyKeptIntoANameAndAnImageSentWithAPromptAndALimitCanRun() {
        assertDoesNotThrow(() -> WorkflowStep.check(List.of(
                new WorkflowStep(List.of(WorkflowAction.limit("5"), WorkflowAction.send("write a prompt", "", "p")), "", "end"),
                new WorkflowStep(List.of(WorkflowAction.image("flux-schnell", "{{p}}", "", "a")), "", "end"),
                new WorkflowStep(List.of(WorkflowAction.send("is this it?", "{{a}}", "")), "", "end"),
                new WorkflowStep(List.of(WorkflowAction.check("OK")), "end", "1"))));
        refused("name the variable the reply is kept under",
                new WorkflowStep(List.of(WorkflowAction.send("x", "", "1 p")), ""));
        refused("{{z}}", new WorkflowStep(List.of(WorkflowAction.send("x", "{{z}}", "")), ""));
        for (String count : new String[] {"", "0", "-1", "2.5", "many"}) {
            refused("give how many times", new WorkflowStep(List.of(WorkflowAction.limit(count)), ""));
        }
    }
}
