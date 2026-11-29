package com.scivicslab.chatui.openaicompat.client;


import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A request that carries the start of its reply sends it as the last assistant message and asks the server to continue it. */
class PrefillRequestBodyTest {

    private static final List<ChatMessage> ONE_TURN = List.of(new ChatMessage.User("hello", List.of()));

    @Test
    void aPrefillIsTheLastAssistantMessageAndTheServerContinuesIt() {
        String body = OpenAiCompatClient.buildRequestBody("m", ONE_TURN, false, 0, true, List.of(), null, true, "Report: ");

        assertTrue(body.contains("{\"role\":\"user\",\"content\":\"hello\"},{\"role\":\"assistant\",\"content\":\"Report: \"}]"), body);
        assertTrue(body.contains("\"continue_final_message\":true"), body);
        assertTrue(body.contains("\"add_generation_prompt\":false"), body);
    }

    @Test
    void noPrefillSendsNeitherTheMessageNorTheFlags() {
        String none = OpenAiCompatClient.buildRequestBody("m", ONE_TURN, false, 0, true, List.of(), null, false, null);
        String empty = OpenAiCompatClient.buildRequestBody("m", ONE_TURN, false, 0, true, List.of(), null, false, "");

        for (String body : List.of(none, empty)) {
            assertFalse(body.contains("continue_final_message"), body);
            assertFalse(body.contains("\"role\":\"assistant\""), body);
        }
    }
}
