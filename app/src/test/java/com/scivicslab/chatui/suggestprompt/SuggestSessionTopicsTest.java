package com.scivicslab.chatui.suggestprompt;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code sessionTopics} of {@link SuggestFrameView}: the topics screen and the steps screen read it (design 340). */
class SuggestSessionTopicsTest {

    private static SuggestFrame.Topic topic(int id, String status, int lastTurn, String delegate,
                                            SuggestFrame.Step... steps) {
        return new SuggestFrame.Topic(id, "Topic " + id, "About " + id, "implement", delegate, status, lastTurn,
                List.of(steps), List.of());
    }

    private static SuggestFrame frame(SuggestFrame.Topic... topics) {
        return new SuggestFrame("project1/chat-01", 1, "An overview.", 9, 3, 1000L, List.of(topics));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> sessionTopics(Map<String, Object> view) {
        return (List<Map<String, Object>>) view.get("sessionTopics");
    }

    @Test
    void openTopicsComeFirstThenDoneEachNewestFirstAndDroppedAreLeftOut() {
        SuggestFrame f = frame(topic(1, "done", 9, null), topic(2, "open", 3, null), topic(3, "dropped", 8, null),
                topic(4, "open", 7, null), topic(5, "done", 2, null));

        List<Map<String, Object>> list = sessionTopics(SuggestFrameView.of(f, 9));

        assertEquals(List.of(4, 2, 1, 5), list.stream().map(t -> t.get("topicId")).toList());
    }

    @Test
    void topicsOfTheSameLastTurnAreNewestFirstByTopicId() {
        SuggestFrame f = frame(topic(1, "open", 5, null), topic(2, "open", 5, null));

        assertEquals(List.of(2, 1), sessionTopics(SuggestFrameView.of(f, 9)).stream().map(t -> t.get("topicId")).toList());
    }

    @Test
    void stepsDoneAndStepsTotalMatchTheProgressOfTheSteps() {
        SuggestFrame f = frame(topic(1, "open", 4, null,
                new SuggestFrame.Step(1, "Read the code", "done", ""),
                new SuggestFrame.Step(2, "Change the code", "in-progress", ""),
                new SuggestFrame.Step(3, "Run the tests", "not-started", ""),
                new SuggestFrame.Step(4, "Write it down", "done", "")));

        Map<String, Object> t = sessionTopics(SuggestFrameView.of(f, 9)).get(0);

        assertEquals(2, t.get("stepsDone"));
        assertEquals(4, t.get("stepsTotal"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void eachTopicCarriesItsStepsInSeqOrderWithTheNoteAndNoStepIsRenumbered() {
        SuggestFrame f = frame(topic(1, "open", 4, null,
                new SuggestFrame.Step(3, "Third", "not-started", "after the second"),
                new SuggestFrame.Step(1, "First", "done", ""),
                new SuggestFrame.Step(2, "Second", "in-progress", "half way")));

        Map<String, Object> t = sessionTopics(SuggestFrameView.of(f, 9)).get(0);
        List<Map<String, Object>> steps = (List<Map<String, Object>>) t.get("steps");

        assertEquals(List.of(1, 2, 3), steps.stream().map(s -> s.get("seq")).toList());
        assertEquals(List.of("First", "Second", "Third"), steps.stream().map(s -> s.get("title")).toList());
        assertEquals(List.of("done", "in-progress", "not-started"), steps.stream().map(s -> s.get("progress")).toList());
        assertEquals(List.of("", "half way", "after the second"), steps.stream().map(s -> s.get("note")).toList());
        assertEquals("About 1", t.get("summary"));
        assertEquals("implement", t.get("workType"));
        assertEquals("open", t.get("status"));
        assertEquals(4, t.get("lastTurn"));
    }

    @Test
    void aDoneTopicHasItsStepsToo() {
        SuggestFrame f = frame(topic(1, "done", 4, null, new SuggestFrame.Step(1, "Only", "done", "")));

        Map<String, Object> t = sessionTopics(SuggestFrameView.of(f, 9)).get(0);

        assertEquals(1, ((List<?>) t.get("steps")).size());
    }

    @Test
    void delegateSquadIsOnlyShownWhenTheConversationHasSubordinates() {
        SuggestFrame f = frame(topic(1, "open", 4, "project1/chat-33"));

        Map<String, Object> with = sessionTopics(SuggestFrameView.of(f, 9, SuggestPromptKeeper.Progress.IDLE,
                new SuggestRelation(false, true))).get(0);
        Map<String, Object> without = sessionTopics(SuggestFrameView.of(f, 9, SuggestPromptKeeper.Progress.IDLE,
                new SuggestRelation(true, false))).get(0);

        assertEquals("project1/chat-33", with.get("delegateSquad"));
        assertNull(without.get("delegateSquad"));
    }

    @Test
    void aFrameWithoutTopicsHasAnEmptyList() {
        assertEquals(List.of(), sessionTopics(SuggestFrameView.of(SuggestFrame.empty("project1/chat-01", 1), 0)));
    }

    @Test
    void theOldTopicsListStaysOpenTopicsOnlyForTheStagedEntry() {
        SuggestFrame f = frame(topic(1, "done", 9, null), topic(2, "open", 3, null));

        Map<String, Object> view = SuggestFrameView.of(f, 9);

        assertEquals(1, ((List<?>) view.get("topics")).size());
        assertEquals(2, sessionTopics(view).size());
        assertTrue(view.containsKey("overview"));
    }
}
