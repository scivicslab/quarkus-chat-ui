package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.core.rest.ChatEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A turn the CLI started by itself arrives in pieces, and is one answer on the screen and in the record. */
class AutonomousTurnTextTest {

    private final List<ChatEvent> pane = new ArrayList<>();
    private final List<String> recorded = new ArrayList<>();
    private final AutonomousTurnText turn =
            new AutonomousTurnText(pane::add, (text, thinking) -> recorded.add(text + "|" + thinking));

    private List<String> sent(String type) {
        return pane.stream().filter(e -> e.type().equals(type)).map(ChatEvent::content).toList();
    }

    private static ChatEvent event(String type, String content) {
        return new ChatEvent(type, content, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
    }

    @Test
    void piecesGrowOneAnswerAndTheResultConfirmsIt() {
        turn.accept(ChatEvent.thinking("hm"));
        turn.accept(ChatEvent.delta("The job "));
        turn.accept(ChatEvent.delta("ended."));
        turn.accept(ChatEvent.result("s", 0, 1));
        turn.close();

        assertEquals(List.of("The job ", "ended."), sent("answer_delta"));
        assertEquals(List.of("The job ended."), sent("delta"));
        assertEquals("result", pane.getLast().type());
        assertEquals(List.of("The job ended.|hm"), recorded);
    }

    @Test
    void theNextTurnOfTheSameDrainStartsAfresh() {
        turn.accept(ChatEvent.delta("One."));
        turn.accept(ChatEvent.result("s", 0, 1));
        turn.accept(ChatEvent.delta("Two."));
        turn.accept(ChatEvent.result("s", 0, 1));

        assertEquals(List.of("One.", "Two."), sent("delta"));
        assertEquals(List.of("One.|", "Two.|"), recorded);
    }

    @Test
    void withdrawnTextIsInNeitherTheAnswerNorTheRecord() {
        turn.accept(ChatEvent.delta("Kept. "));
        turn.accept(ChatEvent.delta("Hal"));
        turn.accept(ChatEvent.textWithdrawn("Hal"));
        turn.accept(ChatEvent.delta("Whole."));
        turn.accept(ChatEvent.result("s", 0, 1));

        assertEquals(List.of("Kept. "), sent("answer_snapshot"));
        assertEquals(List.of("Kept. Whole."), sent("delta"));
        assertEquals(List.of("Kept. Whole.|"), recorded);
        assertTrue(sent("text_withdrawn").isEmpty());
    }

    @Test
    void aRetractionTakesBackTheResponseSinceTheLastToolResult() {
        turn.accept(ChatEvent.delta("Looked. "));
        turn.accept(event("tool_result", "ok"));
        turn.accept(ChatEvent.delta("Withdrawn"));
        turn.accept(event("retraction", "u-1"));
        turn.accept(ChatEvent.delta("Retried."));
        turn.accept(ChatEvent.result("s", 0, 1));

        assertEquals(List.of("Looked. Retried."), sent("delta"));
        assertTrue(sent("retraction").isEmpty());
    }

    @Test
    void textWithoutAResultStaysOnTheScreen() {
        turn.accept(ChatEvent.delta("So far"));
        turn.close();

        assertEquals(List.of("So far"), sent("delta"));
        assertTrue(recorded.isEmpty());
    }
}
