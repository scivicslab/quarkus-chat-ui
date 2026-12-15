package com.scivicslab.chatui.promptlist;

import com.scivicslab.chatui.core.iolog.IoLogDbUrl;
import com.scivicslab.chatui.core.iolog.IoLogStore;
import com.scivicslab.chatui.suggestprompt.H2SuggestRepository;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Prompt lists kept in the instance's one H2 file, beside the I/O log and the Suggest prompt tables
 * (OneH2PerPortAndPromptListSaveLoad_261215_oo01). Against a real file opened with the URL the app uses.
 */
class PromptListRepositoryTest {

    @TempDir
    Path dir;

    private JdbcDataSource dataSource(String dbPath, int port) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(IoLogDbUrl.forPort(dbPath, port, false));
        return ds;
    }

    @Test
    void savedListsAreListedReadReplacedAndDeletedPerProject() {
        PromptListRepository repo = new PromptListRepository(dataSource(dir.resolve("iolog").toString(), 28098));
        repo.save("project1", "plan", List.of("計画を立てて", "反省して"));
        repo.save("project1", "review", List.of("見直して"));
        repo.save("project2", "plan", List.of("other project"));

        assertEquals(List.of("plan", "review"), repo.list("project1").stream().map(PromptListRepository.Entry::name).toList());
        assertEquals(2, repo.list("project1").get(0).count());
        assertEquals(Optional.of(List.of("計画を立てて", "反省して")), repo.read("project1", "plan"));
        assertEquals(Optional.of(List.of("other project")), repo.read("project2", "plan"));

        repo.save("project1", "plan", List.of("書き直した"));
        assertEquals(Optional.of(List.of("書き直した")), repo.read("project1", "plan"));

        assertTrue(repo.delete("project1", "plan"));
        assertFalse(repo.delete("project1", "plan"));
        assertEquals(Optional.empty(), repo.read("project1", "plan"));
        assertEquals(List.of("review"), repo.list("project1").stream().map(PromptListRepository.Entry::name).toList());
    }

    /** One file holds all three, and deleting I/O log sessions leaves the other tables' rows alone. */
    @Test
    void theLogTheSuggestTablesAndThePromptListsShareOneFileAndSurviveLogDeletes() throws Exception {
        String dbPath = dir.resolve("chat-ui-iolog").toString();
        IoLogStore store = new IoLogStore();
        store.useDatabaseAt(dbPath);
        setPortAndCompress(store, 28097);
        long session = store.ensureSession("project1/chat-01");
        store.record(session, "project1/chat-01.chat", "turn1/step1/llm", "hello");
        store.flush();

        JdbcDataSource ds = dataSource(dbPath, 28097);
        PromptListRepository lists = new PromptListRepository(ds);
        new H2SuggestRepository(ds);
        lists.save("project1", "plan", List.of("a", "b"));
        try (Connection c = ds.getConnection()) {
            c.createStatement().execute("INSERT INTO suggest_question VALUES ('common', 'common-1', 't', 1)");
        }

        store.resetSession("project1/chat-01");
        assertEquals(1, store.deleteSession(session), "the old session is deleted");
        store.shutdown();

        try (Stream<Path> files = Files.list(dir)) {
            List<String> dbs = files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".mv.db")).toList();
            System.out.println(dbs);
            assertEquals(List.of("chat-ui-iolog-28097.mv.db"), dbs);
        }
        assertEquals(Optional.of(List.of("a", "b")), lists.read("project1", "plan"));
        try (Connection c = ds.getConnection();
             ResultSet r = c.createStatement().executeQuery("SELECT COUNT(*) FROM suggest_question")) {
            r.next();
            assertEquals(1, r.getInt(1));
        }
    }

    private static void setPortAndCompress(IoLogStore store, int port) throws Exception {
        var portField = IoLogStore.class.getDeclaredField("httpPort");
        portField.setAccessible(true);
        portField.setInt(store, port);
        var compressField = IoLogStore.class.getDeclaredField("compress");
        compressField.setAccessible(true);
        compressField.setBoolean(store, false);
    }
}
