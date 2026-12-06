package com.scivicslab.chatui.suggestprompt;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The request for prompt candidates of a chosen step: no fixed question in between (design 340, screen 3). */
class PromptSuggestionStepTest {

    private static final SuggestFrame.Topic TOPIC = new SuggestFrame.Topic(2, "quarkus-chat-ui の suggest prompt 作成",
            "Make the work frame screens.", "implement", null, "open", 4, List.of(), List.of());
    private static final SuggestFrame.Step STEP = new SuggestFrame.Step(3, "Write the console.js screens",
            "in-progress", "topics first");
    private static final List<PromptSuggestion.Message> RECENT = List.of(
            new PromptSuggestion.Message(true, "Please build it."), new PromptSuggestion.Message(false, "Started."));

    @Test
    void theRequestNamesTheTopicItsSummaryTheStepItsProgressAndItsNoteAndAsksForFourToSixInstructions() {
        String p = PromptSuggestion.followupPromptForFrame(RECENT, TOPIC, STEP, null);

        assertTrue(p.contains("quarkus-chat-ui の suggest prompt 作成"));
        assertTrue(p.contains("Make the work frame screens."));
        assertTrue(p.contains("Write the console.js screens"));
        assertTrue(p.contains("in-progress"));
        assertTrue(p.contains("topics first"));
        assertTrue(p.contains("4 to 6") || p.contains(PromptSuggestion.MIN_COUNT + " to " + PromptSuggestion.MAX_COUNT));
        assertTrue(p.contains("PERSON: Please build it."));
    }

    @Test
    void withoutAFixedQuestionTheRequestDoesNotMentionOne() {
        String p = PromptSuggestion.followupPromptForFrame(RECENT, TOPIC, STEP, null);

        assertFalse(p.contains("What the person wants to ask about it"));
        assertTrue(p.contains("chosen this step"));
    }

    @Test
    void withAFixedQuestionTheRequestIsTheOneItWasBefore() {
        String p = PromptSuggestion.followupPromptForFrame(RECENT, TOPIC, STEP, "How far has it progressed?");

        assertTrue(p.contains("What the person wants to ask about it: How far has it progressed?"));
    }
}
