package com.scivicslab.chatui.suggestprompt;

import com.scivicslab.chatui.suggestprompt.SuggestKeeperDoubles.FakeTurns;
import com.scivicslab.chatui.suggestprompt.SuggestKeeperDoubles.HandDrivenModel;
import com.scivicslab.chatui.suggestprompt.SuggestKeeperDoubles.Mailbox;
import com.scivicslab.chatui.suggestprompt.SuggestKeeperDoubles.Repo;
import com.scivicslab.chatui.suggestprompt.SuggestPromptKeeper.Analysis;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code Analyze conversation} on a work frame that has no topic reads the session again from its first turn, once, at
 * the start of the update the button began (design 340, "会話全体を読む").
 */
class SuggestPromptKeeperRereadTest {

    private static final String SQUAD = "project1/chat-01";

    private final Repo repo = new Repo();
    private final FakeTurns turns = new FakeTurns();
    private final HandDrivenModel model = new HandDrivenModel();
    private final Mailbox mailbox = new Mailbox();
    private final SuggestPromptKeeper keeper = new SuggestPromptKeeper(SQUAD, repo, turns, model, model,
            () -> SuggestRelation.NONE, () -> 1000L);

    SuggestPromptKeeperRereadTest() {
        mailbox.bind(keeper);
    }

    private void frameWith(int digested, List<SuggestFrame.Topic> topics) {
        repo.save(new SuggestFrame(SQUAD, 1, "An overview.", digested, 2, 5L, topics));
        keeper.restore();
    }

    private static SuggestFrame.Topic topic(String status) {
        return new SuggestFrame.Topic(1, "A topic", "", "implement", null, status, 1, List.of(), List.of());
    }

    /** Gives every turn two messages of 3000 characters, so that one request holds exactly one turn. */
    private void longTurns(int upTo) {
        String big = "x".repeat(3000);
        for (int t = 1; t <= upTo; t++) {
            turns.rows.add(new SuggestPatchPrompt.Message(t, true, big));
            turns.rows.add(new SuggestPatchPrompt.Message(t, false, big));
        }
        turns.finished = upTo;
    }

    @Test
    void theButtonOnAFrameWithNoTopicReadsFromTheFirstTurnAndCountsAllTurnsAsUnread() {
        frameWith(1123, List.of());
        turns.finish(1129);

        Analysis a = keeper.analyzeNow();

        assertEquals(Analysis.Kind.STARTED, a.kind());
        assertEquals(1129, a.turns(), "every turn of the session is to be read, not only the six after the mark");
        assertEquals(0, turns.reads.get(0)[0], "the first read starts after turn 0");
        assertEquals(1, model.waiting.size());
    }

    @Test
    void theButtonOnAFrameWithNoTopicRereadsEvenWhenNothingIsNewSinceTheMark() {
        frameWith(6, List.of());
        turns.finish(6);

        assertEquals(Analysis.Kind.STARTED, keeper.analyzeNow().kind());
        assertEquals(0, turns.reads.get(0)[0]);
    }

    @Test
    void aFrameWithATopicIsReadFromTheMarkAsBefore() {
        frameWith(5, List.of(topic("open")));
        turns.finish(7);

        Analysis a = keeper.analyzeNow();

        assertEquals(2, a.turns());
        assertEquals(5, turns.reads.get(0)[0]);
    }

    @Test
    void aDroppedTopicIsStillATopicSoTheFrameIsNotReadAgain() {
        frameWith(5, List.of(topic("dropped")));
        turns.finish(7);

        assertEquals(2, keeper.analyzeNow().turns());
        assertEquals(5, turns.reads.get(0)[0]);
    }

    @Test
    void theIntervalsUpdateNeverRereads() {
        frameWith(5, List.of());
        turns.finish(7);

        keeper.bringUpToDate();

        assertEquals(5, turns.reads.get(0)[0]);
    }

    @Test
    void aCatchUpAfterTheButtonsUpdateDoesNotResetAgain() {
        frameWith(3, List.of());
        longTurns(3);
        model.then("{}").then("{}").then("{}");

        keeper.analyzeNow();
        model.finishOneCall();
        mailbox.drain();   // the keeper sends itself bringUpToDate while turns remain
        model.finishOneCall();
        mailbox.drain();
        model.finishOneCall();
        mailbox.drain();

        List<Integer> starts = turns.reads.stream().map(r -> r[0]).toList();
        assertEquals(List.of(0, 1, 2), starts, "each read begins where the one before ended; nothing is reset again");
        assertEquals(3, model.prompts.size());
        assertEquals(3, keeper.frame().digestedTurn());
    }

    @Test
    void whileACallIsOutTheButtonResetsNothing() {
        frameWith(5, List.of());
        turns.finish(7);
        keeper.bringUpToDate();   // a call is out, read after turn 5

        Analysis a = keeper.analyzeNow();

        assertEquals(Analysis.Kind.ALREADY_RUNNING, a.kind());
        assertEquals(5, keeper.frame().digestedTurn());
    }

    @Test
    void aSessionWithNoFinishedTurnIsNothingNewAndIsNotReset() {
        frameWith(5, List.of());
        turns.finish(0);

        assertEquals(Analysis.Kind.NOTHING_NEW, keeper.analyzeNow().kind());
        assertEquals(5, keeper.frame().digestedTurn());
        assertTrue(model.waiting.isEmpty());
    }
}
