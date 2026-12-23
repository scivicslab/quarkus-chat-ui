package com.scivicslab.chatui.core.actor;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The workflow made from the steps a person lined up in the right pane's Workflow
 * ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}): state {@code n} is step {@code n}, so the interpreter's
 * own current state is the step it is in. A first transition leaves state {@code 0} for step 1; step {@code n} is two
 * transitions from state {@code n}, its actions going to the step it names on success, then {@code carryOn} going to
 * the next step (or {@code end} after the last). The actions are the conversation's {@code workflowActionDispatcher},
 * the interpreter's sibling; a prompt goes as typed.
 */
class ConversationWorkflowYamlTest {

    private static final String DISPATCHER = "p/chat-a.workflowActionDispatcher";

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> transitions(List<WorkflowStep> steps) {
        String yaml = ConversationWorkflow.yaml(DISPATCHER, steps);
        System.out.println(yaml);
        Map<String, Object> doc = new Yaml().load(yaml);
        return (List<Map<String, Object>>) doc.get("steps");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> actions(Map<String, Object> transition) {
        return (List<Map<String, Object>>) transition.get("actions");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> args(Map<String, Object> action) {
        return (Map<String, Object>) action.get("arguments");
    }

    @Test
    void stateNIsStepNItsActionsGoWhereItSaysThenCarryOnToTheNextStep() {
        String prompt = "Reflect: is there a step \"unrelated\" to the purpose?\n- yes: ${x}";
        List<WorkflowStep> steps = List.of(
                new WorkflowStep("addWorker", "w1", "openai-compat", "gemma", "", ""),
                new WorkflowStep("sendTo", "w1", "", "", prompt, "4"),
                WorkflowStep.send("jexl-looking: 'quoted' #not a comment"),
                new WorkflowStep("removeWorker", "52", "", "", "", "end"),
                new WorkflowStep("send", "", "", "", "again", "1"));
        List<Map<String, Object>> t = transitions(steps);
        assertEquals(11, t.size());

        assertEquals(List.of("0", "1"), t.get(0).get("states"));
        assertEquals("start", t.get(0).get("label"));
        // Step n: [n, success] then [n, n+1]; after the last step, end.
        List<List<String>> expected = List.of(
                List.of("1", "2"), List.of("1", "2"),
                List.of("2", "4"), List.of("2", "3"),
                List.of("3", "4"), List.of("3", "4"),
                List.of("4", "end"), List.of("4", "5"),
                List.of("5", "1"), List.of("5", "end"));
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i), t.get(i + 1).get("states"), "transition " + (i + 1));
        }
        for (int n = 1; n <= 5; n++) {
            assertEquals("step-" + n, t.get(2 * n - 1).get("label"));
            assertEquals("skip-" + n, t.get(2 * n).get("label"));
            Map<String, Object> carry = actions(t.get(2 * n)).get(0);
            assertEquals("carryOn", carry.get("method"));
            assertEquals("this", carry.get("actor"));
        }

        // addWorker keeps the new worker's name under its name.
        List<Map<String, Object>> add = actions(t.get(1));
        assertEquals(DISPATCHER, add.get(0).get("actor"));
        assertEquals("addWorker", add.get(0).get("method"));
        assertEquals(Map.of("provider", "openai-compat", "model", "gemma"), args(add.get(0)));
        assertEquals("this", add.get(1).get("actor"));
        assertEquals("putJson", add.get(1).get("method"));
        assertEquals(Map.of("path", "worker_w1", "value", "jexl:result"), args(add.get(1)));

        // sendTo reads a named worker from the state.
        Map<String, Object> sendTo = actions(t.get(3)).get(0);
        assertEquals("sendTo", sendTo.get("method"));
        assertEquals(Map.of("worker", "jexl:state.getString(\"worker_w1\")", "prompt", prompt), args(sendTo));

        // send goes to the conversation itself, as typed: the dispatcher knows which conversation it serves.
        Map<String, Object> send = actions(t.get(5)).get(0);
        assertEquals(DISPATCHER, send.get("actor"));
        assertEquals("send", send.get("method"));
        assertEquals(Map.of("prompt", "jexl-looking: 'quoted' #not a comment"), args(send));

        // An id is passed as it is.
        Map<String, Object> remove = actions(t.get(7)).get(0);
        assertEquals("removeWorker", remove.get("method"));
        assertEquals(Map.of("worker", "52"), args(remove));
    }

    /** WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01. */
    @Test
    void aFailedStepGoesWhereItsOnFailureSaysAndTheNewActionsAreTheInterpretersOwn() {
        List<WorkflowStep> steps = List.of(
                new WorkflowStep(List.of(WorkflowAction.readList("/w/refs.txt")), ""),
                new WorkflowStep(List.of(WorkflowAction.nextItem()), "", "4"),
                new WorkflowStep(List.of(WorkflowAction.send("read it")), "2"),
                new WorkflowStep(List.of(WorkflowAction.check("COMPLETE")), "end", "1"));
        List<Map<String, Object>> t = transitions(steps);
        List<List<String>> expected = List.of(
                List.of("1", "2"), List.of("1", "2"),
                List.of("2", "3"), List.of("2", "4"),
                List.of("3", "2"), List.of("3", "4"),
                List.of("4", "end"), List.of("4", "1"));
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i), t.get(i + 1).get("states"), "transition " + (i + 1));
        }
        // readList reads through the files actor and keeps the lines as the list.
        List<Map<String, Object>> read = actions(t.get(1));
        assertEquals("files", read.get(0).get("actor"));
        assertEquals("read", read.get(0).get("method"));
        assertEquals(Map.of("path", "/w/refs.txt"), args(read.get(0)));
        assertEquals(Map.of("path", "list", "value", "jexl:result"), args(read.get(1)));
        // nextItem and check are actions the interpreter already has.
        Map<String, Object> next = actions(t.get(3)).get(0);
        assertEquals("this", next.get("actor"));
        assertEquals("takeNext", next.get("method"));
        assertEquals(List.of("list", "item"), next.get("arguments"));
        // send keeps the reply, which check reads.
        List<Map<String, Object>> send = actions(t.get(5));
        assertEquals(List.of("send", "putJson"), send.stream().map(a -> a.get("method")).toList());
        assertEquals(Map.of("path", "lastReply", "value", "jexl:result"), args(send.get(1)));
        Map<String, Object> check = actions(t.get(7)).get(0);
        assertEquals("this", check.get("actor"));
        assertEquals("checkState", check.get("method"));
        assertEquals(List.of("lastReply", "COMPLETE"), check.get("arguments"));
    }

    /** WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01. */
    @Test
    @SuppressWarnings("unchecked")
    void aTextWithNamesIsKeptAsTypedAndFilledInFromTheStateSoNoTypedTextIsInAnExpression() {
        String prompt = "Read {{item}} about \"{{target}}\"; it's {{target}}.\n' + state + '";
        String yaml = ConversationWorkflow.yaml(DISPATCHER, List.of(WorkflowStep.send(prompt)),
                Map.of("target", "GRCh38 \"FASTA\""));
        System.out.println(yaml);
        List<Map<String, Object>> t = (List<Map<String, Object>>) ((Map<String, Object>) new Yaml().load(yaml)).get("steps");
        // The values are put into the state at the start.
        List<Map<String, Object>> start = actions(t.get(0));
        assertEquals(Map.of("path", "param_target", "value", "GRCh38 \"FASTA\""), args(start.get(start.size() - 1)));
        List<Map<String, Object>> send = actions(t.get(1));
        assertEquals(List.of("putJson", "send", "putJson"), send.stream().map(a -> a.get("method")).toList());
        assertEquals(Map.of("path", "template", "value", prompt), args(send.get(0)));
        assertEquals(Map.of("prompt", "jexl:state.getString(\"template\")"
                + ".replace(\"{{item}}\", state.getString(\"item\"))"
                + ".replace(\"{{target}}\", state.getString(\"param_target\"))"), args(send.get(1)));
    }

    @Test
    void everyActionRunsDirectSoItsWaitIsOnTheInterpretersVirtualThread() {
        List<Map<String, Object>> t = transitions(List.of(
                new WorkflowStep(List.of(new WorkflowAction("addWorker", "w1", "", "", ""),
                        new WorkflowAction("sendTo", "w1", "", "", "hi")), ""),
                WorkflowStep.send("x"),
                new WorkflowStep("removeWorker", "w1", "", "", "", "")));
        for (Map<String, Object> transition : t) {
            for (Map<String, Object> action : actions(transition)) {
                assertEquals("direct", action.get("execution"), transition.get("label") + " " + action.get("method"));
            }
        }
    }

    @Test
    void aStepOfSeveralActionsIsOneTransitionHoldingThemInOrder() {
        List<Map<String, Object>> t = transitions(List.of(new WorkflowStep(List.of(
                new WorkflowAction("addWorker", "w1", "", "", ""),
                new WorkflowAction("sendTo", "w1", "", "", "hi"),
                new WorkflowAction("removeWorker", "w1", "", "", "")), "")));
        assertEquals(3, t.size());
        assertEquals(List.of("1", "end"), t.get(1).get("states"));
        assertEquals(List.of("addWorker", "putJson", "sendTo", "putJson", "removeWorker"),
                actions(t.get(1)).stream().map(a -> a.get("method")).toList());
        assertEquals(List.of("1", "end"), t.get(2).get("states"));
        assertEquals("carryOn", actions(t.get(2)).get(0).get("method"));
    }

    /**
     * ImageBackendComfyUi_261223_oo01: an image row asks the dispatcher for an image of the graph, with its prompt and
     * input image filled in from the state, and keeps the path it answers under the row's {@code into} name.
     */
    @Test
    void anImageRowKeepsThePathItAnswersUnderItsName() {
        List<Map<String, Object>> t = transitions(List.of(
                new WorkflowStep(List.of(WorkflowAction.image("flux-schnell", "a red bicycle", "", "a")), ""),
                new WorkflowStep(List.of(WorkflowAction.image("img2img-flux-schnell", "paint {{a}} blue", "{{a}}", "b")), "")));
        List<Map<String, Object>> start = actions(t.get(0));
        assertEquals(1, start.stream().filter(a -> a.get("arguments") instanceof Map<?, ?>
                        && Map.of("path", "param_a", "value", "").equals(args(a))).count(),
                "the name is there from the start");
        List<Map<String, Object>> first = actions(t.get(1));
        assertEquals(List.of("image", "putJson"), first.stream().map(a -> a.get("method")).toList());
        assertEquals(DISPATCHER, first.get(0).get("actor"));
        assertEquals(Map.of("graph", "flux-schnell", "prompt", "a red bicycle", "image", ""), args(first.get(0)));
        assertEquals(Map.of("path", "param_a", "value", "jexl:result"), args(first.get(1)));
        List<Map<String, Object>> second = actions(t.get(3));
        assertEquals(List.of("putJson", "putJson", "image", "putJson"), second.stream().map(a -> a.get("method")).toList());
        assertEquals(Map.of("graph", "img2img-flux-schnell",
                "prompt", "jexl:state.getString(\"template\").replace(\"{{a}}\", state.getString(\"param_a\"))",
                "image", "jexl:state.getString(\"template_image\").replace(\"{{a}}\", state.getString(\"param_a\"))"),
                args(second.get(2)));
        assertEquals(Map.of("path", "param_b", "value", "jexl:result"), args(second.get(3)));
    }

    /**
     * ImageReviewLoop_261223_oo01: a reply is kept as the latest one and under the row's {@code into} name; an image
     * goes with the prompt; a limit counts under a key of its own, which every run starts empty.
     */
    @Test
    void aSendKeepsItsReplyUnderItsNameAndSendsAnImageAndALimitCounts() {
        List<Map<String, Object>> t = transitions(List.of(
                new WorkflowStep(List.of(WorkflowAction.limit("5"), WorkflowAction.send("write", "", "p")), "", "end"),
                new WorkflowStep(List.of(WorkflowAction.limit("2"), WorkflowAction.image("flux-schnell", "{{p}}", "", "a")), ""),
                new WorkflowStep(List.of(WorkflowAction.send("judge", "{{a}}", "")), "")));
        List<Map<String, Object>> start = actions(t.get(0));
        for (String key : List.of("param_p", "param_a", "limit_1_1", "limit_2_1")) {
            assertEquals(1, start.stream().filter(a -> a.get("arguments") instanceof Map<?, ?>
                    && Map.of("path", key, "value", "").equals(args(a))).count(), key + " is empty at the start");
        }
        List<Map<String, Object>> first = actions(t.get(1));
        assertEquals(List.of("countUp", "send", "putJson", "putJson"), first.stream().map(a -> a.get("method")).toList());
        assertEquals("this", first.get(0).get("actor"));
        assertEquals(List.of("limit_1_1", "5"), first.get(0).get("arguments"));
        assertEquals(Map.of("prompt", "write"), args(first.get(1)));
        assertEquals(Map.of("path", "lastReply", "value", "jexl:result"), args(first.get(2)));
        assertEquals(Map.of("path", "param_p", "value", "jexl:state.getString(\"lastReply\")"), args(first.get(3)));
        assertEquals(List.of("limit_2_1", "2"), actions(t.get(3)).get(0).get("arguments"));
        List<Map<String, Object>> third = actions(t.get(5));
        assertEquals(List.of("putJson", "send", "putJson"), third.stream().map(a -> a.get("method")).toList());
        assertEquals(Map.of("prompt", "judge",
                "image", "jexl:state.getString(\"template_image\").replace(\"{{a}}\", state.getString(\"param_a\"))"),
                args(third.get(1)));
    }
}
