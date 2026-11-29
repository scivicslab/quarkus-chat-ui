package com.scivicslab.chatui.suggestprompt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@link SuggestDigest} puts in the JSON the local LLM is given. */
class SuggestDigestTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static SuggestFrame frame(String delegate) {
        return new SuggestFrame("project1/chat-01", 1, "Rebuilding the connector.", 4, 2, 5L, List.of(
                new SuggestFrame.Topic(2, "Design", "", "design", delegate, "open", 4, List.of(), List.of()),
                new SuggestFrame.Topic(1, "Rename", "rename step", "implement", delegate, "open", 4,
                        List.of(new SuggestFrame.Step(1, "Move classes", "done", "n1"),
                                new SuggestFrame.Step(2, "Fix tests", "not-started", "")),
                        List.of(new SuggestFrame.Term("epoch", 3))),
                new SuggestFrame.Topic(3, "Old", "", "write", delegate, "dropped", 1, List.of(), List.of())));
    }

    @Test
    void theJsonHasTheKeysAndOrderOfTheDesignAndTopicsInIdOrderWithoutTheDroppedOne() {
        String json = SuggestDigest.of(frame("project1/chat-33"), new SuggestRelation(false, true));
        assertEquals("{\"has_superior\":false,\"has_subordinates\":true,\"overview\":\"Rebuilding the connector.\",\"topics\":["
                + "{\"topic_id\":1,\"title\":\"Rename\",\"summary\":\"rename step\",\"work_type\":\"implement\","
                + "\"status\":\"open\",\"delegate_squad\":\"project1/chat-33\","
                + "\"steps\":[{\"seq\":1,\"title\":\"Move classes\",\"progress\":\"done\",\"note\":\"n1\"},"
                + "{\"seq\":2,\"title\":\"Fix tests\",\"progress\":\"not-started\",\"note\":\"\"}],\"terms\":[\"epoch\"]},"
                + "{\"topic_id\":2,\"title\":\"Design\",\"summary\":\"\",\"work_type\":\"design\",\"status\":\"open\","
                + "\"delegate_squad\":\"project1/chat-33\",\"steps\":[],\"terms\":[]}]}", json);
    }

    @Test
    void delegateSquadIsWrittenOnlyWhenTheConversationHasSubordinatesAndTheTopicHasOne() throws Exception {
        for (SuggestRelation r : new SuggestRelation[]{SuggestRelation.NONE, new SuggestRelation(true, false)}) {
            JsonNode root = JSON.readTree(SuggestDigest.of(frame("project1/chat-33"), r));
            assertEquals(r.hasSuperior(), root.get("has_superior").asBoolean());
            assertFalse(root.get("has_subordinates").asBoolean());
            assertFalse(root.get("topics").get(0).has("delegate_squad"), r.toString());
        }
        JsonNode none = JSON.readTree(SuggestDigest.of(frame(null), new SuggestRelation(false, true)));
        assertFalse(none.get("topics").get(0).has("delegate_squad"), "subordinates, but no delegate set");
    }

    @Test
    void aConversationWithBothASuperiorAndSubordinatesReportsBothAndShowsTheDelegate() throws Exception {
        JsonNode root = JSON.readTree(SuggestDigest.of(frame("project1/chat-33"), new SuggestRelation(true, true)));
        assertTrue(root.get("has_superior").asBoolean());
        assertTrue(root.get("has_subordinates").asBoolean());
        assertEquals("project1/chat-33", root.get("topics").get(0).get("delegate_squad").asText());
        assertFalse(root.has("role"), "no stored role is in the digest");
    }

    @Test
    void anEmptyFrameGivesNoTopicsAndQuotesAreEscaped() throws Exception {
        assertEquals("{\"has_superior\":false,\"has_subordinates\":false,\"overview\":\"\",\"topics\":[]}",
                SuggestDigest.of(SuggestFrame.empty("project1/chat-01", 1), SuggestRelation.NONE));
        List<SuggestFrame.Topic> topics = new ArrayList<>();
        topics.add(new SuggestFrame.Topic(1, "say \"hi\"\nnow", "", "write", null, "open", 1, List.of(), List.of()));
        JsonNode root = JSON.readTree(SuggestDigest.of(new SuggestFrame("s", 1, "", 0, 1, 1L, topics), SuggestRelation.NONE));
        assertEquals("say \"hi\"\nnow", root.get("topics").get(0).get("title").asText());
    }
}
