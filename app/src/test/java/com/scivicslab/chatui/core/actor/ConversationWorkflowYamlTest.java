package com.scivicslab.chatui.core.actor;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The workflow made from the prompts a person lined up in the right pane's Workflow
 * ({@code ConversationWorkflowPanel_261215_oo01}): one {@code chats.ask} step per prompt, in order,
 * with the prompt text exactly as typed, and an end step.
 */
class ConversationWorkflowYamlTest {

    @Test
    @SuppressWarnings("unchecked")
    void onePromptIsOneAskStepInOrderThenTheEnd() {
        List<String> prompts = List.of(
                "Make a plan",
                "Reflect: is there a step \"unrelated\" to the purpose?\n- yes: ${x}",
                "jexl-looking: 'quoted' #not a comment");

        String yaml = ConversationWorkflow.yaml("chat-a", "chat-a.workflow", prompts);
        Map<String, Object> doc = new Yaml().load(yaml);
        List<Map<String, Object>> steps = (List<Map<String, Object>>) doc.get("steps");

        List<Map<String, Object>> asks = steps.stream()
                .filter(s -> ((List<Map<String, Object>>) s.get("actions")).stream()
                        .anyMatch(a -> "chats".equals(a.get("actor")) && "ask".equals(a.get("method"))))
                .toList();
        assertEquals(3, asks.size(), yaml);
        for (int i = 0; i < 3; i++) {
            Map<String, Object> step = asks.get(i);
            assertEquals(List.of(String.valueOf(i), String.valueOf(i + 1)), step.get("states"), yaml);
            Map<String, Object> args = (Map<String, Object>)
                    ((List<Map<String, Object>>) step.get("actions")).get(0).get("arguments");
            assertEquals("chat-a", args.get("chat"));
            assertEquals(prompts.get(i), args.get("prompt"));
            assertEquals("chat-a.workflow", args.get("waiter"));
        }

        boolean finishes = steps.stream().anyMatch(s ->
                List.of("3", "end").equals(s.get("states"))
                        && ((List<Map<String, Object>>) s.get("actions")).stream()
                                .anyMatch(a -> "finish".equals(a.get("method"))));
        assertEquals(true, finishes, yaml);
    }
}
