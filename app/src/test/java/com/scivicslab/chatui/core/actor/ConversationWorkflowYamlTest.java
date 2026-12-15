package com.scivicslab.chatui.core.actor;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The workflow made from the rows a person lined up in the right pane's Workflow
 * ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}): row {@code n} is two steps from state {@code n-1},
 * its action going to the row it names on success, then {@code carryOn} going to the next row; a prompt goes as typed.
 */
class ConversationWorkflowYamlTest {

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> steps(List<WorkflowRow> rows) {
        String yaml = ConversationWorkflow.yaml("p/chat-a", "p/chat-a.workflow", rows);
        System.out.println(yaml);
        Map<String, Object> doc = new Yaml().load(yaml);
        return (List<Map<String, Object>>) doc.get("steps");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> actions(Map<String, Object> step) {
        return (List<Map<String, Object>>) step.get("actions");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> args(Map<String, Object> action) {
        return (Map<String, Object>) action.get("arguments");
    }

    @Test
    void eachRowIsItsActionToTheRowItNamesThenCarryOnToTheNextRow() {
        String prompt = "Reflect: is there a step \"unrelated\" to the purpose?\n- yes: ${x}";
        List<WorkflowRow> rows = List.of(
                new WorkflowRow("addWorker", "w1", "openai-compat", "gemma", "", ""),
                new WorkflowRow("sendTo", "w1", "", "", prompt, "4"),
                WorkflowRow.send("jexl-looking: 'quoted' #not a comment"),
                new WorkflowRow("removeWorker", "52", "", "", "", "end"),
                new WorkflowRow("send", "", "", "", "again", "1"));
        List<Map<String, Object>> steps = steps(rows);
        assertEquals(11, steps.size());

        // Row n: [n-1, success] then [n-1, n].
        List<List<String>> expected = List.of(
                List.of("0", "1"), List.of("0", "1"),
                List.of("1", "3"), List.of("1", "2"),
                List.of("2", "3"), List.of("2", "3"),
                List.of("3", "5"), List.of("3", "4"),
                List.of("4", "0"), List.of("4", "5"),
                List.of("5", "end"));
        for (int i = 0; i < expected.size(); i++) assertEquals(expected.get(i), steps.get(i).get("states"), "step " + i);
        for (int n = 1; n <= 5; n++) {
            assertEquals("row-" + n, steps.get(2 * n - 2).get("label"));
            Map<String, Object> carry = actions(steps.get(2 * n - 1)).get(0);
            assertEquals("carryOn", carry.get("method"));
            assertEquals("this", carry.get("actor"));
            assertEquals("direct", carry.get("execution"));
        }
        assertEquals("finish", actions(steps.get(10)).get(0).get("method"));

        // addWorker keeps the new worker's name under its name.
        List<Map<String, Object>> add = actions(steps.get(0));
        assertEquals("addWorker", add.get(0).get("method"));
        assertEquals(Map.of("chat", "p/chat-a", "provider", "openai-compat", "model", "gemma"), args(add.get(0)));
        assertEquals("putJson", add.get(1).get("method"));
        assertEquals(Map.of("path", "worker_w1", "value", "jexl:result"), args(add.get(1)));

        // sendTo reads a named worker from the state.
        Map<String, Object> sendTo = actions(steps.get(2)).get(0);
        assertEquals("askWorker", sendTo.get("method"));
        assertEquals("jexl:state.getString(\"worker_w1\")", args(sendTo).get("worker"));
        assertEquals(prompt, args(sendTo).get("prompt"));
        assertEquals("p/chat-a.workflow", args(sendTo).get("waiter"));

        // send goes to the conversation itself, as typed.
        Map<String, Object> send = actions(steps.get(4)).get(0);
        assertEquals("ask", send.get("method"));
        assertEquals("p/chat-a", args(send).get("chat"));
        assertEquals("jexl-looking: 'quoted' #not a comment", args(send).get("prompt"));

        // An id is passed as it is.
        Map<String, Object> remove = actions(steps.get(6)).get(0);
        assertEquals("removeWorker", remove.get("method"));
        assertEquals(Map.of("chat", "p/chat-a", "worker", "52"), args(remove));
    }

    @Test
    void aRowOfSeveralActionsIsOneStepHoldingThemInOrder() {
        List<Map<String, Object>> steps = steps(List.of(new WorkflowRow(List.of(
                new WorkflowAction("addWorker", "w1", "", "", ""),
                new WorkflowAction("sendTo", "w1", "", "", "hi"),
                new WorkflowAction("removeWorker", "w1", "", "", "")), "")));
        assertEquals(3, steps.size());
        assertEquals(List.of("0", "1"), steps.get(0).get("states"));
        assertEquals(List.of("addWorker", "putJson", "askWorker", "removeWorker"),
                actions(steps.get(0)).stream().map(a -> a.get("method")).toList());
        assertEquals("carryOn", actions(steps.get(1)).get(0).get("method"));
    }
}
