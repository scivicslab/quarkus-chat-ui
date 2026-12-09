package com.scivicslab.chatui.core.iolog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Every read of the I/O log views answers from the rows it needs, not from the whole session. The session built here
 * holds about four times as many characters as the test JVM's heap ({@code -Xmx128m}, set for this class alone by the
 * second surefire execution in {@code app/pom.xml}), so a read that loads the whole session runs out of memory, and
 * one that reads only what it shows does not.
 */
class IoLogRowsMemoryTest {

    private static final int TURNS = 200;
    private static final int LLM_BODY_CHARS = 3_000_000;

    private static final String LLM_MESSAGE_SQL =
            "'REQUEST:' || CHAR(10) || REPEAT('x', " + LLM_BODY_CHARS + ") || CHAR(10) || CHAR(10) || 'RESPONSE:' || CHAR(10) || 'ok'"
                    + " || CHAR(10) || CHAR(10) || 'USAGE: promptTokens=1000 cacheCreationTokens=100 cacheReadTokens=200 completionTokens=5'";

    private static void insert(Connection c, long sid, String label, String messageSql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO logs (session_id, node_id, label, level, message) VALUES (?, 'project1/chat-01.chat', ?, 'INFO', "
                        + messageSql + ")")) {
            ps.setLong(1, sid);
            ps.setString(2, label);
            ps.executeUpdate();
        }
    }

    @Test
    void everyViewReadsOnlyTheRowsItShows(@TempDir Path dir) throws Exception {
        IoLogStore log = new IoLogStore();
        log.useDatabaseAt(dir.resolve("big").toString());
        log.compress = true;
        try {
            long sid = log.ensureSession("project1/chat-01");
            log.flush();
            long fullId = -1;
            try (Connection c = DriverManager.getConnection(log.jdbcUrl())) {
                for (int t = 1; t <= TURNS; t++) {
                    insert(c, sid, "turn" + t + "/question", "'QUESTION:' || CHAR(10) || 'question " + t + "'");
                    insert(c, sid, "turn" + t + "/step1/llm", LLM_MESSAGE_SQL);
                    insert(c, sid, "turn" + t + "/conversation",
                            "'QUESTION:' || CHAR(10) || 'question " + t + "' || CHAR(10) || CHAR(10) || 'ANSWER:' || CHAR(10) || 'answer " + t + "'");
                    insert(c, sid, "turn" + t + "/model-limits",
                            "'MODEL: m" + t + "' || CHAR(10) || 'CONTEXT_WINDOW: 200000' || CHAR(10) || 'MAX_OUTPUT_TOKENS: 8000' || CHAR(10) || 'EFFORT: '");
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT id FROM logs WHERE session_id = ? AND label = 'turn5/step1/llm'")) {
                    ps.setLong(1, sid);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                        fullId = rs.getLong(1);
                    }
                }
            }
            long bodyChars = (long) TURNS * LLM_BODY_CHARS;
            assertTrue(bodyChars > 4L * Runtime.getRuntime().maxMemory(),
                    "the session must be four times the heap: body=" + bodyChars + " heap=" + Runtime.getRuntime().maxMemory());

            IoLogView view = IoLogView.over(log);

            var turns = view.conversation(sid, 5);
            assertEquals(5, turns.size());
            assertEquals("answer " + TURNS, turns.get(4).answer());
            assertEquals(TURNS, view.lastTurnNumber(sid));

            var heads = view.turnHeads(sid, 0, 10);
            assertEquals(10, heads.size());
            assertEquals(TURNS, heads.get(0).turn());

            var trace = view.traceTurn(sid, 3);
            assertNotNull(trace);
            assertEquals(3, trace.turn());

            var tokens = view.tokens(sid);
            assertEquals(TURNS, tokens.requests().size());
            assertEquals(1000, tokens.requests().get(0).total());

            assertEquals("m" + TURNS, view.modelLimits(sid).model());

            var full = view.fullMessage(sid, fullId);
            assertTrue(full.length() > LLM_BODY_CHARS);
            assertEquals("", view.fullMessage(sid, -42));

            // The Tokens tab's breakdown reads the latest requests only.
            // Rows come one at a time and none is kept.
            int[] seen = {0};
            long[] prompt = {0};
            view.llmRowsLatest(sid, 2000, r -> { seen[0]++; prompt[0] += r.prompt(); });
            assertEquals(TURNS, seen[0]);
            assertEquals(TURNS * 1000L, prompt[0]);
            assertEquals(TURNS, view.llmRowCount(sid));
        } finally {
            log.close();
        }
    }
}
