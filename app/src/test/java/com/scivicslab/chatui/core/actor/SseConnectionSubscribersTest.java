package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.core.rest.ChatEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A conversation can be open in several browser tabs, and a tab can lose its stream for a moment. The
 * answer that ends a turn must reach every tab that is listening, and a tab that was away must be given
 * the answer it missed, once. (Seen on project5/chat-01 turn 141: the answer was in the history, not on
 * the screen.)
 */
class SseConnectionSubscribersTest {

    @Test
    void everyOpenStreamReceivesTheAnswer() {
        try (SseRig rig = new SseRig()) {
            SseRig.Browser first = rig.open();
            SseRig.Browser second = rig.open();

            rig.emit(ChatEvent.delta("the answer"));
            rig.emit(ChatEvent.result("s", 0, 1));

            assertEquals(List.of("delta", "result"), first.types());
            assertEquals(List.of("delta", "result"), second.types(), "a second tab must not take the stream from the first");
        }
    }

    @Test
    void aStreamThatLeftIsDroppedAndTheOthersKeepGoing() {
        try (SseRig rig = new SseRig()) {
            SseRig.Browser stays = rig.open();
            SseRig.Browser leaves = rig.open();
            leaves.leave();

            rig.emit(ChatEvent.delta("after one tab closed"));

            assertEquals(List.of("delta"), stays.types());
        }
    }

    @Test
    void everyEventCarriesAnIncreasingSequenceNumber() {
        try (SseRig rig = new SseRig()) {
            SseRig.Browser tab = rig.open();

            rig.emit(ChatEvent.thinking("a"));
            rig.emit(ChatEvent.delta("b"));
            rig.emit(ChatEvent.result("s", 0, 1));

            List<Long> seqs = tab.events().stream().map(e -> e.get("seq").asLong()).toList();
            assertEquals(3, seqs.size());
            assertTrue(seqs.get(0) < seqs.get(1) && seqs.get(1) < seqs.get(2), "seq must increase: " + seqs);
        }
    }

    @Test
    void aTabThatMissedTheAnswerIsGivenIt() {
        try (SseRig rig = new SseRig()) {
            SseRig.Browser tab = rig.open();
            rig.emit(ChatEvent.user("question"));
            long seen = tab.lastSeq();
            tab.leave();                                   // the stream drops mid-turn ...

            rig.emit(ChatEvent.thinking("working"));
            rig.emit(ChatEvent.delta("the answer"));       // ... the answer is sent while nobody listens
            rig.emit(ChatEvent.result("s", 0, 1));

            SseRig.Browser back = rig.reopenAfter(seen);

            assertEquals(List.of("delta", "result"), back.types());
            assertEquals("the answer", back.events().get(0).get("content").asText());
        }
    }

    @Test
    void aTabThatSawTheAnswerIsNotGivenItAgain() {
        try (SseRig rig = new SseRig()) {
            SseRig.Browser tab = rig.open();
            rig.emit(ChatEvent.delta("the answer"));
            rig.emit(ChatEvent.result("s", 0, 1));
            long seen = tab.lastSeq();
            tab.leave();

            SseRig.Browser back = rig.reopenAfter(seen);

            assertEquals(List.of(), back.types(), "the pane already drew the answer, so nothing is replayed");
        }
    }

    @Test
    void aFreshPageIsNotGivenOldEvents() {
        try (SseRig rig = new SseRig()) {
            rig.emit(ChatEvent.delta("an old answer"));
            rig.emit(ChatEvent.result("s", 0, 1));

            SseRig.Browser fresh = rig.open();

            assertEquals(List.of(), fresh.types(), "a page that has just loaded drew the history from GET /conversation");
        }
    }

    @Test
    void activityAndProvisionalAnswerStayOutOfTheReplayedEventsAndComeAsSnapshots() {
        try (SseRig rig = new SseRig()) {
            SseRig.Browser tab = rig.open();
            rig.emit(ChatEvent.user("question"));
            long seen = tab.lastSeq();
            tab.leave();

            rig.emit(ChatEvent.thinking("step one"));
            rig.emit(ChatEvent.answerDelta("so far"));

            SseRig.Browser back = rig.reopenAfter(seen);

            assertEquals(List.of("thinking_snapshot", "answer_snapshot"), back.types());
            assertFalse(back.types().contains("thinking"));
        }
    }

    @Test
    void theReplayIsBoundedAndKeepsTheNewest() {
        try (SseRig rig = new SseRig()) {
            SseRig.Browser tab = rig.open();
            long seen = tab.lastSeq();
            tab.leave();
            for (int i = 0; i < SseConnection.REPLAY_EVENTS + 50; i++) rig.emit(ChatEvent.info("n" + i));

            SseRig.Browser back = rig.reopenAfter(seen);

            List<String> contents = back.events().stream().map(e -> e.get("content").asText()).toList();
            assertEquals(SseConnection.REPLAY_EVENTS, contents.size());
            assertEquals("n" + (SseConnection.REPLAY_EVENTS + 49), contents.get(contents.size() - 1));
        }
    }
}
