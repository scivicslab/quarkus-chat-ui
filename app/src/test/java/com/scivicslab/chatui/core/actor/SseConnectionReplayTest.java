package com.scivicslab.chatui.core.actor;

import com.fasterxml.jackson.databind.JsonNode;
import com.scivicslab.chatui.core.rest.ChatEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A browser that leaves a conversation mid-turn and comes back opens a new stream. The activity
 * text emitted while it was away is what that stream has to begin with.
 */
class SseConnectionReplayTest {

    @Test
    void activityEmittedWhileAwayIsReplayedAsOneSnapshot() {
        try (SseRig rig = new SseRig()) {
            rig.open().leave();                       // the browser was here ... and has since left
            rig.emit(ChatEvent.thinking("step one "));
            rig.emit(ChatEvent.thinking("step two"));

            List<JsonNode> events = rig.open().events();

            assertEquals("thinking_snapshot", events.get(0).get("type").asText());
            assertEquals("step one step two", events.get(0).get("content").asText());
        }
    }

    @Test
    void activityEmittedBeforeAnyBrowserConnectedIsReplayed() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.thinking("early"));

            assertEquals("early", rig.open().events().get(0).get("content").asText());
        }
    }

    @Test
    void aResultAloneEndsTheTurn() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.thinking("working"));
            rig.emit(ChatEvent.result("s", 0, 1));

            assertTrue(rig.open().events().isEmpty(), "result ends the turn, so the stream opens empty");
        }
    }

    @Test
    void aDeltaAloneEndsTheActivity() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.thinking("working"));
            rig.emit(ChatEvent.delta("the answer"));

            assertTrue(rig.open().events().isEmpty(), "the pane drops its activity text at the answer, so none is replayed");
        }
    }

    @Test
    void anErrorEndsTheTurnToo() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.thinking("working"));
            rig.emit(ChatEvent.error("boom"));

            assertTrue(rig.open().events().isEmpty());
        }
    }

    @Test
    void onlyTheTailIsKept() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.thinking("x".repeat(SseConnection.ACTIVITY_TAIL_CHARS)));
            rig.emit(ChatEvent.thinking("END"));

            String content = rig.open().events().get(0).get("content").asText();

            assertEquals(SseConnection.ACTIVITY_TAIL_CHARS, content.length());
            assertTrue(content.endsWith("END"));
        }
    }

    @Test
    void aProvisionalAnswerEmittedWhileAwayIsReplayedAsOneSnapshot() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.answerDelta("The answer "));
            rig.emit(ChatEvent.answerDelta("so far"));

            JsonNode event = rig.open().events().get(0);

            assertEquals("answer_snapshot", event.get("type").asText());
            assertEquals("The answer so far", event.get("content").asText());
        }
    }

    @Test
    void aRetractedAnswerIsReplayedAsActivityNotAsAnAnswer() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.answerDelta("Let me check. "));
            rig.emit(ChatEvent.answerRetract());
            rig.emit(ChatEvent.thinking("<invoke name=\"calc\">"));

            List<JsonNode> events = rig.open().events();

            assertEquals("thinking_snapshot", events.get(0).get("type").asText());
            assertEquals("Let me check. <invoke name=\"calc\">", events.get(0).get("content").asText());
        }
    }

    @Test
    void theConfirmedAnswerEndsTheProvisionalOne() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.answerDelta("candidate"));
            rig.emit(ChatEvent.delta("candidate, confirmed"));

            assertTrue(rig.open().events().isEmpty(), "the pane has the confirmed answer; nothing is replayed");
        }
    }

    @Test
    void anErrorEndsTheProvisionalAnswer() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.answerDelta("candidate"));
            rig.emit(ChatEvent.error("boom"));

            assertTrue(rig.open().events().isEmpty());
        }
    }

    @Test
    void aProvisionalAnswerCutShortWhileAwayIsReplayedAsItIsNow() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.answerDelta("Complete. Half an ans"));
            rig.emit(ChatEvent.answerSnapshot("Complete. "));
            rig.emit(ChatEvent.answerDelta("Whole."));

            assertEquals("Complete. Whole.", rig.open().events().get(0).get("content").asText());
        }
    }

    @Test
    void aProvisionalAnswerWithdrawnWhollyIsNotReplayed() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.answerDelta("Half an ans"));
            rig.emit(ChatEvent.answerSnapshot(""));

            assertTrue(rig.open().events().isEmpty());
        }
    }
}
