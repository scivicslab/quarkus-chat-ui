package com.scivicslab.chatui.core.actor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("PinnedBubbles_261227_oo01")
@DisplayName("再起動で戻した行の turnId")
class RestoredTurnIdSurvivesRestartTest {

    @Test
    @DisplayName("質問と回答の行は turnN/ids の turnId を持ち、失敗の行は持たない")
    void restoredLinesCarryTheRecordedTurnId(@TempDir Path dir) throws Exception {
        String name = ChatUiActorSystem.chatActorName("project1", "01");
        try (SystemsOnOneLog systems = new SystemsOnOneLog(dir.resolve("restored-ids"))) {
            long session = systems.log.ensureSession(name);
            String first = name + ":s" + session + ":t1";
            String second = name + ":s" + session + ":t2";
            systems.log.record(session, "agent", "turn1/ids", ChatSession.TURN_ID_MARKER + " " + first);
            systems.log.record(session, "agent", "turn1/conversation",
                    ChatSession.CONVERSATION_QUESTION_MARKER + "\nq1\n\n"
                            + ChatSession.CONVERSATION_ANSWER_MARKER + "\na1");
            systems.log.record(session, "agent", "turn2/ids", ChatSession.TURN_ID_MARKER + " " + second);
            systems.log.record(session, "agent", "turn2/conversation",
                    ChatSession.CONVERSATION_QUESTION_MARKER + "\nq2\n\n"
                            + ChatSession.CONVERSATION_ERROR_MARKER + "\nboom");

            ChatUiActorSystem restarted = systems.start();
            ChatSessionIIAR chat = restarted.getChatSession("project1", "01");
            chat.tell(a -> { }).get(10, TimeUnit.SECONDS);
            List<ChatSession.HistoryEntry> history = chat.getHistorySnapshotDirect();

            assertEquals(List.of("user=" + first, "assistant=" + first, "user=" + second, "error=null"),
                    history.stream().map(h -> h.role() + "=" + h.turnId()).toList());
        }
    }
}
