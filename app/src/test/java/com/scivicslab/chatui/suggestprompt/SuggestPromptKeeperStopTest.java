package com.scivicslab.chatui.suggestprompt;

import com.scivicslab.chatui.suggestprompt.SuggestKeeperDoubles.FakeTurns;
import com.scivicslab.chatui.suggestprompt.SuggestKeeperDoubles.HandDrivenModel;
import com.scivicslab.chatui.suggestprompt.SuggestKeeperDoubles.Mailbox;
import com.scivicslab.chatui.suggestprompt.SuggestKeeperDoubles.Repo;
import com.scivicslab.chatui.suggestprompt.SuggestPromptKeeper.Analysis;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** While the conversation's update is stopped, the keeper starts no call, and drops the result of a call already out. */
class SuggestPromptKeeperStopTest {

    private final Repo repo = new Repo();
    private final FakeTurns turns = new FakeTurns();
    private final HandDrivenModel model = new HandDrivenModel();
    private final Mailbox mailbox = new Mailbox();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final SuggestPromptKeeper keeper = new SuggestPromptKeeper("project1/chat-02", repo, turns, model, model,
            () -> SuggestRelation.NONE, () -> 1000L, stopped::get);

    SuggestPromptKeeperStopTest() {
        mailbox.bind(keeper);
        keeper.startNewFrame();
    }

    @Test
    void aStoppedKeeperStartsNoCall() {
        turns.finish(3);
        stopped.set(true);

        keeper.bringUpToDate();

        assertTrue(model.waiting.isEmpty());
        assertFalse(keeper.calling());
    }

    @Test
    void theAnalyzeButtonStillRunsWhileStoppedAndCallsForAPerson() {
        turns.finish(3);
        stopped.set(true);

        assertEquals(Analysis.Kind.STARTED, keeper.analyzeNow().kind());
        model.finishOneCall();
        mailbox.drain();

        assertEquals(1, model.promptsForPerson.size(), "the call was made for a waiting person");
        assertEquals(3, keeper.frame().digestedTurn(), "its result was kept although the update is stopped");
        assertFalse(keeper.progress().running());
    }

    @Test
    void theIntervalsCallIsNotMadeForAPerson() {
        turns.finish(3);

        keeper.bringUpToDate();
        model.finishOneCall();
        mailbox.drain();

        assertEquals(1, model.prompts.size());
        assertTrue(model.promptsForPerson.isEmpty());
    }

    @Test
    void afterAButtonRunEndsTheStopHoldsAgain() {
        turns.finish(3);
        stopped.set(true);
        keeper.analyzeNow();
        model.finishOneCall();
        mailbox.drain();
        turns.finish(5);

        keeper.bringUpToDate();

        assertTrue(model.waiting.isEmpty(), "the stop works again once the person's run has ended");
    }

    @Test
    void theResultOfACallThatWasOutWhenItWasStoppedIsDropped() {
        turns.finish(3);
        keeper.bringUpToDate();
        assertEquals(1, model.waiting.size());
        int savesBefore = repo.saves.size();
        stopped.set(true);

        model.finishOneCall();
        mailbox.drain();

        assertEquals(savesBefore, repo.saves.size(), "nothing was saved from the dropped reply");
        assertEquals(0, keeper.frame().digestedTurn(), "the turns stay unread");
        assertFalse(keeper.calling());
        assertFalse(keeper.progress().running());
    }

    @Test
    void afterResumingTheSameTurnsAreReadAgain() {
        turns.finish(3);
        stopped.set(true);
        keeper.bringUpToDate();
        stopped.set(false);

        keeper.bringUpToDate();

        assertEquals(1, model.waiting.size());
    }
}
