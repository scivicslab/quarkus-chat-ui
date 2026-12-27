package com.scivicslab.chatui.core.panels;

import com.scivicslab.chatui.core.iolog.IoLogStore;
import com.scivicslab.chatui.panel.logsearch.LogSearchPanel;
import com.scivicslab.pojoactor.action.ActionResult;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Log Search screen's answers ({@code ReloadablePanels_261227_oo01}), over a database {@link IoLogStore} wrote:
 * what is held in place is that its SQL matches the schema and the labels this program writes.
 */
class LogSearchPanelTest {

    @TempDir
    static Path dir;

    private static IoLogStore store;
    private static long worked;

    /**
     * project1/chat-01 has six turns about AI-DLC and one about something else; project5/chat-01 has one, and a request
     * that repeats the word; project3/chat-07 has none, but a topic.
     */
    @BeforeAll
    static void record() throws Exception {
        store = new IoLogStore();
        store.useDatabaseAt(dir.resolve("log-search").toString());
        worked = store.ensureSession("project1/chat-01");
        for (int turn = 1; turn <= 6; turn++) {
            store.record(worked, "agent", "turn" + turn + "/question", "QUESTION:\nabout AI-DLC, part " + turn);
            store.record(worked, "agent", "turn" + turn + "/conversation",
                    "QUESTION:\nabout AI-DLC, part " + turn + "\n\nANSWER:\nthe Workflow of stage " + turn);
        }
        store.record(worked, "agent", "turn7/question", "QUESTION:\nsomething else, 100% done");
        store.record(worked, "agent", "settings", "a row whose label names no turn");

        long mentioned = store.ensureSession("project5/chat-01");
        store.record(mentioned, "agent", "turn1/conversation", "QUESTION:\nhello\n\nANSWER:\nas we did for ai-dlc before");
        store.record(mentioned, "agent", "turn2/step1/llm", "REQUEST:\nas we did for ai-dlc before\n\nRESPONSE:\nyes, the 全文検索 of quarkus");
        store.record(mentioned, "agent", "turn2/conversation", "QUESTION:\nthanks\n\nANSWER:\nyes");

        long topicOnly = store.ensureSession("project3/chat-07");
        store.record(topicOnly, "agent", "turn1/conversation", "QUESTION:\nread these papers\n\nANSWER:\nread");
        store.flush();
    }

    @AfterAll
    static void close() {
        store.close();
    }

    /** The topic table is made by Suggest prompt, so a database that never used it has none. */
    private static void topic(boolean there) throws Exception {
        try (Connection c = DriverManager.getConnection(store.urlForReading()); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS suggest_topic");
            if (!there) return;
            s.execute("CREATE TABLE suggest_topic (squad VARCHAR(255) NOT NULL, epoch INT NOT NULL, topic_id INT NOT NULL, "
                    + "title VARCHAR(1000), summary CLOB, last_turn INT)");
            s.execute("INSERT INTO suggest_topic VALUES ('project3/chat-07', 1, 1, 'A survey', 'papers about AI-DLC', 1), "
                    + "('project5/chat-01', 1, 1, 'Greetings', 'nothing much', 2)");
        }
    }

    private static IoLogStore storeAt(String name) {
        IoLogStore made = new IoLogStore();
        made.useDatabaseAt(dir.resolve(name).toString());
        return made;
    }

    private static void sql(IoLogStore in, String statement) throws Exception {
        try (Connection c = DriverManager.getConnection(in.urlForReading()); Statement s = c.createStatement()) {
            s.execute(statement);
        }
    }

    private static JSONArray hitsIn(IoLogStore in, String query) {
        return askIn(in, Map.of("view", "messages", "q", query)).getJSONArray("hits");
    }

    private static JSONObject ask(Map<String, Object> params) {
        return askIn(store, params);
    }

    private static JSONObject askIn(IoLogStore in, Map<String, Object> params) {
        ActionResult result = new LogSearchPanel().callByActionName("query",
                new JSONObject().put("jdbcUrl", in.urlForReading()).put("params", new JSONObject(params)).toString());
        assertTrue(result.isSuccess(), result.getResult());
        return new JSONObject(result.getResult());
    }

    private static List<String> each(JSONArray rows, String key) {
        List<String> values = new ArrayList<>();
        for (Object row : rows) values.add(String.valueOf(((JSONObject) row).get(key)));
        return values;
    }

    @Test
    void theConversationsThatWorkedOnItComeBeforeThoseThatMentionIt() throws Exception {
        topic(true);
        JSONArray found = ask(Map.of("view", "conversations", "q", "AI-DLC")).getJSONArray("conversations");

        assertEquals(List.of("project1/chat-01", "project3/chat-07", "project5/chat-01"), each(found, "name"));
        assertEquals(List.of("working", "working", "mentioned"), each(found, "group"));
        assertEquals(List.of("6", "0", "1"), each(found, "matched"), "a question recorded twice is one turn");
        assertEquals(List.of("7", "1", "2"), each(found, "turns"));
        assertEquals("[\"A survey\"]", found.getJSONObject(1).getJSONArray("topics").toString());
        assertEquals("Greetings", found.getJSONObject(2).getString("latestTopic"));
        assertTrue(found.getJSONObject(2).getString("snippet").contains("as we did for ai-dlc"), found.toString());
    }

    @Test
    void withoutTopicsTheTurnsDecide() throws Exception {
        topic(false);
        JSONArray found = ask(Map.of("view", "conversations", "q", "AI-DLC")).getJSONArray("conversations");

        assertEquals(List.of("project1/chat-01", "project5/chat-01"), each(found, "name"));
    }

    @Test
    void everyWordHasToOccurInTheSameTurn() throws Exception {
        topic(false);
        assertEquals(List.of("project1/chat-01"),
                each(ask(Map.of("view", "conversations", "q", "ai-dlc\u3000workflow")).getJSONArray("conversations"), "name"));
        assertEquals(0, ask(Map.of("view", "conversations", "q", "AI-DLC something")).getJSONArray("conversations").length(),
                "said in the same conversation, but in different turns");
    }

    @Test
    void theTurnsOfAConversationAreReadWhole() {
        JSONArray turns = ask(Map.of("view", "turns", "q", "AI-DLC", "conversation", "project1/chat-01")).getJSONArray("turns");
        assertEquals(List.of("1", "2", "3", "4", "5", "6"), each(turns, "turn"));
        assertEquals("about AI-DLC, part 1", turns.getJSONObject(0).getString("question"));

        // The parameters of a URL are strings.
        JSONObject turn = ask(Map.of("view", "turn", "session", String.valueOf(worked), "turn", "2"));
        assertEquals("about AI-DLC, part 2", turn.getString("question"));
        assertEquals("the Workflow of stage 2", turn.getString("answer"));
        assertEquals("", ask(Map.of("view", "turn", "session", worked, "turn", 7)).getString("answer"), "not answered yet");
    }

    private static List<String> labelsWith(String query) {
        return each(ask(Map.of("view", "messages", "q", query)).getJSONArray("hits"), "label");
    }

    @Test
    void byMessageFindsEveryKindOfEntryNewestFirst() {
        JSONObject found = ask(Map.of("view", "messages", "q", "yes"));
        assertEquals(List.of("turn2/conversation", "turn2/step1/llm"), each(found.getJSONArray("hits"), "label"));
        assertFalse(found.getBoolean("limited"));

        JSONObject one = ask(Map.of("view", "messages", "q", "yes", "limit", "1"));
        assertEquals(1, one.getJSONArray("hits").length());
        assertTrue(one.getBoolean("limited"), "so the screen can say there are more");
    }

    @Test
    void ofACallToAModelOnlyTheAnswerIsSearched() {
        assertEquals(List.of("turn1/conversation"), labelsWith("as we did"), "the request repeats what has an entry of its own");
    }

    @Test
    void byMessageFindsAnyPartOfAWord() {
        for (String part : List.of("quark", "QUARKUS", "検索", "全文検索", "索", "k", "検索 quark")) {
            assertTrue(labelsWith(part).contains("turn2/step1/llm"), part);
        }
        for (String other : List.of("索検", "quarks", "検索 absent", "鯨")) assertEquals(List.of(), labelsWith(other), other);
        assertTrue(labelsWith("e").contains("settings") && labelsWith("n").contains("settings"), "one letter, also the last of a text");
    }

    @Test
    void whatIsRecordedOrDeletedAfterASearchCountsInTheNext() throws Exception {
        IoLogStore changing = storeAt("changing");
        try {
            long session = changing.ensureSession("project1/chat-01");
            changing.record(session, "agent", "turn1/question", "a whale");
            assertEquals(1, hitsIn(changing, "whale").length());

            changing.record(session, "agent", "turn2/question", "another whale");
            assertEquals(2, hitsIn(changing, "whale").length());

            sql(changing, "DELETE FROM logs WHERE label = 'turn1/question'");
            assertEquals(List.of("turn2/question"), each(hitsIn(changing, "whale"), "label"));
            assertEquals(1, askIn(changing, Map.of("view", "index")).getInt("indexed"), "gone from the index as well");

            sql(changing, "DELETE FROM logs");
            sql(changing, "ALTER TABLE logs ALTER COLUMN id RESTART WITH 1");
            changing.record(session, "agent", "turn3/question", "a dolphin");
            assertEquals(1, hitsIn(changing, "dolphin").length(), "a database that began again");
            assertEquals(0, hitsIn(changing, "whale").length());
        } finally {
            changing.close();
        }
    }

    @Test
    void indexingGoesOnWhereItStopped() throws Exception {
        IoLogStore large = storeAt("large");
        try {
            long session = large.ensureSession("project1/chat-01");
            large.record(session, "agent", "turn1/question", "the first");
            // About a second is for one call; this is more than it can index in that.
            sql(large, "INSERT INTO logs (session_id, timestamp, node_id, label, level, message) "
                    + "SELECT " + session + ", CURRENT_TIMESTAMP, 'agent', 'turn2/step' || x || '/tool', 'INFO', "
                    + "REPEAT(RANDOM_UUID() || ' ', 3000) FROM SYSTEM_RANGE(1, 600)");
            large.record(session, "agent", "turn3/question", "the last");

            JSONObject first = askIn(large, Map.of("view", "index"));
            assertFalse(first.getBoolean("complete"), first.toString());
            assertEquals(602, first.getInt("entries"));
            long before = first.getLong("indexed");
            assertTrue(before > 0, first.toString());
            JSONObject progress = first;
            for (int call = 0; call < 200 && !progress.getBoolean("complete"); call++) {
                progress = askIn(large, Map.of("view", "index"));
                assertTrue(progress.getLong("indexed") >= before, progress + " after " + before);
                before = progress.getLong("indexed");
            }
            assertEquals(602, progress.getInt("indexed"), progress.toString());
            assertEquals(1, hitsIn(large, "the first").length());
            assertEquals(1, hitsIn(large, "the last").length());
        } finally {
            large.close();
        }
    }

    @Test
    void whileThePanelBeingReplacedIsStillWritingWhatIsIndexedAnswers() throws Exception {
        IoLogStore shared = storeAt("shared");
        try {
            long session = shared.ensureSession("project1/chat-01");
            shared.record(session, "agent", "turn1/question", "a whale");
            shared.flush();
            assertEquals(1, hitsIn(shared, "whale").length());
            shared.record(session, "agent", "turn2/question", "a second whale");
            shared.flush();

            Path index;
            try (Stream<Path> files = Files.list(dir)) {
                index = files.filter(f -> f.getFileName().toString().matches("shared-.*[.]lucene-.*")).findFirst().orElseThrow();
            }
            // The other version's Lucene is in another class loader and shares nothing with this one but the lock file.
            try (FileChannel other = FileChannel.open(index.resolve("write.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock held = other.lock()) {
                assertTrue(held.isValid());
                JSONObject found = askIn(shared, Map.of("view", "messages", "q", "whale"));
                assertEquals(1, found.getJSONArray("hits").length());
                assertFalse(found.getBoolean("complete"), found.toString());
            }
            assertEquals(2, hitsIn(shared, "whale").length());
        } finally {
            shared.close();
        }
    }

    @Test
    void theSnippetIsTheTextAroundTheWordOnOneLine() throws Exception {
        IoLogStore lengthy = storeAt("long");
        try {
            long session = lengthy.ensureSession("project1/chat-01");
            lengthy.record(session, "agent", "turn1/question", "before\n".repeat(500) + "the Blue\n\n Heron" + "\nafter".repeat(500));
            String snippet = hitsIn(lengthy, "heron").getJSONObject(0).getString("snippet");
            assertTrue(snippet.contains("before the Blue Heron after"), snippet);
            assertTrue(snippet.startsWith("…") && snippet.endsWith("…"), snippet);
            assertTrue(snippet.length() <= 282, snippet);
        } finally {
            lengthy.close();
        }
    }

    @Test
    void aMessageOutsideAnyTurnIsFoundToo() {
        JSONObject hit = ask(Map.of("view", "messages", "q", "names no turn")).getJSONArray("hits").getJSONObject(0);
        assertEquals(-1, hit.getInt("turn"));
        assertEquals("a row whose label names no turn", ask(Map.of("view", "entry", "id", hit.getLong("id"))).getString("text"));
    }

    @Test
    void aPercentSignIsAPercentSign() {
        assertEquals(1, ask(Map.of("view", "messages", "q", "100%")).getJSONArray("hits").length());
        assertEquals(0, ask(Map.of("view", "messages", "q", "about%part")).getJSONArray("hits").length());
    }

    @Test
    void theEntriesOfATurnAreListedInOrder() {
        assertEquals(List.of("turn1/question", "turn1/conversation"),
                each(ask(Map.of("view", "trace", "session", worked, "turn", 1)).getJSONArray("entries"), "label"));
    }

    @Test
    void nothingAskedFindsNothingRatherThanEverything() {
        assertEquals(0, ask(Map.of("view", "conversations", "q", "  ")).getJSONArray("conversations").length());
        assertEquals(0, ask(Map.of("view", "messages")).getJSONArray("hits").length());
        assertEquals(3, ask(Map.of("view", "overview")).getInt("conversations"));
    }

    @Test
    void theScreenDescribesItselfAndHasAPage() {
        LogSearchPanel panel = new LogSearchPanel();
        assertEquals("Log Search", new JSONObject(panel.callByActionName("describe", "").getResult()).getString("title"));
        assertTrue(panel.callByActionName("page", "").getResult().contains("By conversation"));
        assertFalse(panel.callByActionName("query", "{\"jdbcUrl\":\"\",\"params\":{\"view\":\"nonsense\"}}").isSuccess());
    }
}
