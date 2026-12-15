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
        assertEquals("../" + DISPATCHER, add.get(0).get("actor"));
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
        assertEquals("../" + DISPATCHER, send.get("actor"));
        assertEquals("send", send.get("method"));
        assertEquals(Map.of("prompt", "jexl-looking: 'quoted' #not a comment"), args(send));

        // An id is passed as it is.
        Map<String, Object> remove = actions(t.get(7)).get(0);
        assertEquals("removeWorker", remove.get("method"));
        assertEquals(Map.of("worker", "52"), args(remove));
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
        assertEquals(List.of("addWorker", "putJson", "sendTo", "removeWorker"),
                actions(t.get(1)).stream().map(a -> a.get("method")).toList());
        assertEquals(List.of("1", "end"), t.get(2).get("states"));
        assertEquals("carryOn", actions(t.get(2)).get(0).get("method"));
    }
}
