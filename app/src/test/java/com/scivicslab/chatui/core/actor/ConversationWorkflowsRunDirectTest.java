package com.scivicslab.chatui.core.actor;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The workflows a conversation runs on its own actor thread touch the conversation's own fields, so every one of their
 * actions must say {@code execution: direct}. A step without it runs on a real thread of the managed pool, off the
 * conversation's actor thread, and would mutate those fields racing with the conversation's messages.
 */
class ConversationWorkflowsRunDirectTest {

    private static final List<String> CONVERSATION_WORKFLOWS = List.of(
            "chat-session-agent-loop.yaml",
            "plain-text-no-context-loop.yaml",
            "prompt-construction-default.yaml",
            "prompt-construction-no-context.yaml");

    @Test
    @SuppressWarnings("unchecked")
    void everyActionOfTheWorkflowsAConversationRunsIsDirect() throws Exception {
        List<String> notDirect = new ArrayList<>();
        int actions = 0;
        for (String file : CONVERSATION_WORKFLOWS) {
            try (InputStream in = getClass().getResourceAsStream("/workflows/" + file)) {
                assertNotNull(in, file + " is on the classpath");
                Map<String, Object> doc = new Yaml().load(in);
                for (Map<String, Object> step : (List<Map<String, Object>>) doc.get("steps")) {
                    for (Map<String, Object> action : (List<Map<String, Object>>) step.get("actions")) {
                        actions++;
                        if (!"direct".equals(action.get("execution"))) {
                            notDirect.add(file + ": " + action.get("actor") + "." + action.get("method"));
                        }
                    }
                }
            }
        }
        assertTrue(actions > 40, "the actions were found (" + actions + ")");
        assertEquals(List.of(), notDirect, "actions that run on a pool thread, off the conversation's actor thread");
    }
}
