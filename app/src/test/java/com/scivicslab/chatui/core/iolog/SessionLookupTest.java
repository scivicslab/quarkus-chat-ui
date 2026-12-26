package com.scivicslab.chatui.core.iolog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A session is found by its name however many were opened after it ({@code SessionLookupByName_261226_oo01}). */
@DisplayName("セッションは、あとに何件増えても名前で見つかる")
class SessionLookupTest {

    private static final int OPENED_LATER = 200;

    @TempDir Path dir;
    private IoLogStore log;

    @BeforeEach
    void setUp() {
        log = open();
    }

    @AfterEach
    void tearDown() {
        log.shutdown();
    }

    /** A store on the same file, as a restarted process has: it remembers no session itself. */
    private IoLogStore open() {
        IoLogStore store = new IoLogStore();
        store.useDatabaseAt(dir.resolve("session-lookup").toString());
        return store;
    }

    private void openLaterSessions() {
        for (int i = 0; i < OPENED_LATER; i++) log.store().startSession("chat-ui-job-project9/job-" + i, 1);
    }

    @Test
    @DisplayName("200 件あとに開かれても、会話とプロジェクトのセッションが見つかる")
    void oldSessions_areFoundAfterARestart() {
        long conversation = log.ensureSession("project1/chat-01");
        long project = log.ensureProjectSession("project1");
        openLaterSessions();
        log.shutdown();
        log = open();

        assertEquals(conversation, log.findResumableSession("project1/chat-01"));
        assertEquals(project, log.findProjectSession("project1"));
        assertEquals(project, log.ensureProjectSession("project1"), "a second session was opened for the project");
    }

    @Test
    @DisplayName("200 件あとに開かれても、会話とプロジェクトが一覧に出る")
    void oldSessions_areListed() {
        log.ensureSession("project1/chat-01");
        log.ensureProjectSession("project1");
        openLaterSessions();

        assertEquals(List.of("project1/chat-01"), log.resumableConversationSquads());
        assertEquals(List.of("project1/chat-01"), log.recordedConversationSquads());
        assertEquals(List.of("project1"), log.runningProjectIds());
    }

    @Test
    @DisplayName("会話を終えた直後は、終えたセッションが見つからず、記録の一覧には残る")
    void endedSession_isNotResumed() {
        log.ensureSession("project1/chat-01");
        log.resetSession("project1/chat-01");

        assertEquals(-1, log.findResumableSession("project1/chat-01"));
        assertTrue(log.resumableConversationSquads().isEmpty());
        assertEquals(List.of("project1/chat-01"), log.recordedConversationSquads());
    }

    @Test
    @DisplayName("会話は新しい順、プロジェクトは古い順に並ぶ")
    void lists_keepTheirOrder() {
        for (String project : List.of("project1", "project2")) {
            log.ensureProjectSession(project);
            log.ensureSession(project + "/chat-01");
        }

        assertEquals(List.of("project2/chat-01", "project1/chat-01"), log.resumableConversationSquads());
        assertEquals(List.of("project1", "project2"), log.runningProjectIds());
    }
}
