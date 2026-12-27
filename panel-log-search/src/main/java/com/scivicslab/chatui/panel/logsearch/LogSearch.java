package com.scivicslab.chatui.panel.logsearch;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Searches the I/O log database, by conversation and by message ({@code ReloadablePanels_261227_oo01}).
 *
 * <p>A query is one or more words with blanks between them, and all of them have to occur. A word is looked for as a
 * substring, without regard to case: Japanese text has no blanks to split on, and a morphological analyser drops the
 * proper nouns its dictionary does not carry. By message looks it up in {@link LogIndex}; reading every entry took half a
 * minute for a word that hardly occurs.</p>
 *
 * <p>By conversation reads only what a person would call the conversation: the question and the final answer of each
 * turn. A request to the model repeats the whole history, so searching those too would find a word in every turn after
 * the one it was said in.</p>
 */
final class LogSearch {

    /**
     * From this many matching turns on, a conversation counts as working on what was searched for even when no topic of
     * its says so. Five would take in conversations that only named it in passing (checked on this program's own log).
     */
    private static final int WORKING_TURNS = 10;

    /** A short conversation counts from this many on, when they are at least a quarter of its turns. */
    private static final int WORKING_TURNS_OF_A_SHORT_ONE = 3;

    /** What the body prefixes a conversation's name with to name its session. */
    private static final String CONVERSATION_PREFIX = "chat-ui-conversation-";

    /** How much of a message is shown on each side of the match. */
    private static final int SNIPPET_MARGIN = 140;

    /** How much of a question stands for it in the list of turns. */
    private static final int QUESTION_CHARS = 300;

    /** How much of one entry is sent to the page: a request to a model can be megabytes. */
    private static final int ENTRY_CHARS = 200_000;

    /** About how long one call may go on indexing. */
    private static final long INDEXING_MILLIS = 1000;

    private static final Pattern TURN = Pattern.compile("turn(\\d+)/.*", Pattern.DOTALL);

    private static final String ANSWER = "\n\nANSWER:\n";

    private final String jdbcUrl;

    LogSearch(String jdbcUrl) {
        this.jdbcUrl = jdbcUrl;
    }

    private Connection open() throws SQLException {
        return DriverManager.getConnection(jdbcUrl);
    }

    /** @return how much there is to search: {@code conversations}, {@code entries}, {@code newest} */
    JSONObject overview() throws SQLException {
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement("""
                SELECT (SELECT COUNT(DISTINCT workflow_name) FROM sessions WHERE workflow_name LIKE ?) AS conversations,
                       (SELECT COUNT(*) FROM logs) AS entries,
                       (SELECT MAX(timestamp) FROM logs) AS newest
                """)) {
            ps.setString(1, CONVERSATION_PREFIX + "%");
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new JSONObject().put("conversations", rs.getLong("conversations"))
                        .put("entries", rs.getLong("entries")).put("newest", text(rs.getTimestamp("newest")));
            }
        }
    }

    // ── By conversation ─────────────────────────────────────────────────────

    /** One turn: the texts of its question and its final answer, whichever were recorded. */
    private static final class Turn {
        final String conversation;
        final long session;
        final int number;
        Timestamp when;
        String text = "";

        Turn(String conversation, long session, int number, Timestamp when) {
            this.conversation = conversation;
            this.session = session;
            this.number = number;
            this.when = when;
        }
    }

    /** What the search found out about one conversation. */
    private static final class Found {
        int turns;
        int matched;
        Timestamp first;
        Timestamp last;
        String snippet = "";
        final Map<String, Integer> days = new TreeMap<>();
        final Set<String> matchingTopics = new LinkedHashSet<>();
        String latestTopic = "";
    }

    /**
     * Which conversations a query is about.
     *
     * @param query the words
     * @return {@code conversations}, each with {@code group} {@code working} or {@code mentioned}, the working ones
     *         first and in each group the one with the most matching turns first; {@code from} and {@code to}, the days
     *         all of them lie between
     */
    JSONObject conversations(String query) throws SQLException {
        List<String> words = words(query);
        JSONArray out = new JSONArray();
        JSONObject result = new JSONObject().put("conversations", out).put("from", "").put("to", "");
        if (words.isEmpty()) return result;

        Map<String, Found> found = new HashMap<>();
        try (Connection c = open()) {
            for (Turn turn : turnsOf(c, null)) {
                Found f = found.computeIfAbsent(turn.conversation, k -> new Found());
                f.turns++;
                if (!containsAll(turn.text, words)) continue;
                f.matched++;
                f.days.merge(turn.when.toLocalDateTime().toLocalDate().toString(), 1, Integer::sum);
                if (f.first == null || turn.when.before(f.first)) f.first = turn.when;
                if (f.last == null || !turn.when.before(f.last)) {
                    f.last = turn.when;
                    f.snippet = snippet(turn.text, words);
                }
            }
            readTopics(c, words, found);
        }

        record Named(String name, Found found) {
            boolean working() {
                return !found.matchingTopics.isEmpty() || found.matched >= WORKING_TURNS
                        || found.matched >= WORKING_TURNS_OF_A_SHORT_ONE && found.matched * 4 >= found.turns;
            }
        }
        List<Named> hits = found.entrySet().stream()
                .filter(e -> e.getValue().matched > 0 || !e.getValue().matchingTopics.isEmpty())
                .map(e -> new Named(e.getKey(), e.getValue()))
                .sorted(Comparator.comparing((Named n) -> !n.working())
                        .thenComparing(n -> -n.found.matched).thenComparing(Named::name))
                .toList();
        String from = "";
        String to = "";
        for (Named n : hits) {
            Found f = n.found;
            for (String day : f.days.keySet()) {
                if (from.isEmpty() || day.compareTo(from) < 0) from = day;
                if (day.compareTo(to) > 0) to = day;
            }
            out.put(new JSONObject()
                    .put("name", n.name)
                    .put("group", n.working() ? "working" : "mentioned")
                    .put("topics", new JSONArray(f.matchingTopics))
                    .put("latestTopic", f.latestTopic)
                    .put("matched", f.matched)
                    .put("turns", f.turns)
                    .put("first", text(f.first))
                    .put("last", text(f.last))
                    .put("snippet", f.snippet)
                    .put("days", new JSONObject(f.days)));
        }
        return result.put("from", from).put("to", to);
    }

    /**
     * The matching turns of one conversation, oldest first.
     *
     * @return {@code turns}, each with {@code session}, {@code turn}, {@code when} and the beginning of its
     *         {@code question}
     */
    JSONObject turns(String query, String conversation) throws SQLException {
        List<String> words = words(query);
        JSONArray out = new JSONArray();
        if (!words.isEmpty()) {
            try (Connection c = open()) {
                List<Turn> turns = new ArrayList<>(turnsOf(c, conversation));
                turns.sort(Comparator.comparing((Turn t) -> t.when));
                for (Turn t : turns) {
                    if (!containsAll(t.text, words)) continue;
                    String question = flat(questionOf(t.text));
                    out.put(new JSONObject().put("session", t.session).put("turn", t.number).put("when", text(t.when))
                            .put("question", question.length() <= QUESTION_CHARS ? question
                                    : question.substring(0, QUESTION_CHARS) + "…"));
                }
            }
        }
        return new JSONObject().put("turns", out);
    }

    /** One turn whole: its {@code question} and its {@code answer}. */
    JSONObject turn(long session, int number) throws SQLException {
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(
                "SELECT label, message FROM logs WHERE session_id = ? AND label IN (?, ?) ORDER BY id")) {
            ps.setLong(1, session);
            ps.setString(2, "turn" + number + "/question");
            ps.setString(3, "turn" + number + "/conversation");
            String text = "";
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) text = longer(text, nz(rs.getString("message")));
            }
            return new JSONObject().put("question", questionOf(text)).put("answer", answerOf(text));
        }
    }

    /**
     * Every turn of every conversation, or of one. The question is recorded when the turn begins and again, with the
     * answer, when it ends; both rows are the same turn.
     */
    private static java.util.Collection<Turn> turnsOf(Connection c, String conversation) throws SQLException {
        Map<String, Turn> turns = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT s.workflow_name, l.session_id, l.label, l.timestamp, l.message
                FROM logs l JOIN sessions s ON s.id = l.session_id
                WHERE s.workflow_name %s ? AND REGEXP_LIKE(l.label, '^turn[0-9]+/(question|conversation)$')
                ORDER BY l.id
                """.formatted(conversation == null ? "LIKE" : "="))) {
            ps.setString(1, CONVERSATION_PREFIX + (conversation == null ? "%" : conversation));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long session = rs.getLong("session_id");
                    int number = turnOf(rs.getString("label"));
                    Timestamp when = rs.getTimestamp("timestamp");
                    String name = conversationOf(rs.getString("workflow_name"));
                    Turn turn = turns.computeIfAbsent(session + "/" + number, k -> new Turn(name, session, number, when));
                    turn.text = longer(turn.text, nz(rs.getString("message")));
                }
            }
        }
        return turns.values();
    }

    /**
     * Adds the topics Suggest prompt has written down for each conversation. An instance that never used it has no such
     * table, and then only the turns decide.
     */
    private static void readTopics(Connection c, List<String> words, Map<String, Found> found) throws SQLException {
        try (ResultSet table = c.getMetaData().getTables(null, null, "SUGGEST_TOPIC", null)) {
            if (!table.next()) return;
        }
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT squad, title, summary FROM suggest_topic ORDER BY squad, epoch DESC, last_turn DESC, topic_id DESC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Found f = found.computeIfAbsent(rs.getString("squad"), k -> new Found());
                String title = nz(rs.getString("title"));
                if (f.latestTopic.isEmpty()) f.latestTopic = title;
                if (containsAll(title + "\n" + nz(rs.getString("summary")), words)) f.matchingTopics.add(title);
            }
        }
    }

    // ── By message ──────────────────────────────────────────────────────────

    /**
     * The entries whose text contains the query, of every kind the log holds; of a call to a model, only what the model
     * answered is searched.
     *
     * @return {@code hits}, newest first, {@code limited}, true when there were more than {@code limit}, and how far the
     *         index is, as {@link #index} returns it: until it is complete the newest entries are not found
     */
    JSONObject messages(String query, int limit) throws SQLException, IOException {
        List<String> words = words(query);
        JSONArray hits = new JSONArray();
        JSONObject result = new JSONObject().put("hits", hits).put("limited", false);
        if (words.isEmpty()) return result;
        LogIndex index = new LogIndex(jdbcUrl);
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement("""
                SELECT l.id, l.session_id, l.timestamp, l.node_id, l.label, l.message, s.workflow_name
                FROM logs l LEFT JOIN sessions s ON s.id = l.session_id
                WHERE l.id = ?
                """)) {
            put(result, index.catchUp(c, INDEXING_MILLIS));
            LogIndex.Hits found = index.search(words, limit);
            for (long id : found.ids()) {
                ps.setLong(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) continue;
                    String label = nz(rs.getString("label"));
                    hits.put(new JSONObject()
                            .put("id", id)
                            .put("session", rs.getLong("session_id"))
                            .put("when", text(rs.getTimestamp("timestamp")))
                            .put("conversation", conversationOf(rs.getString("workflow_name")))
                            .put("agent", nz(rs.getString("node_id")))
                            .put("label", label)
                            .put("turn", turnOf(label))
                            .put("snippet", snippet(LogIndex.searchable(label, rs.getString("message")), words)));
                }
            }
            return result.put("limited", found.more());
        }
    }

    /**
     * Goes on indexing for about a second. The first time there is too much for one call, and a call holds up the others.
     *
     * @return {@code indexed} of {@code entries}, and {@code complete}
     */
    JSONObject index() throws SQLException, IOException {
        try (Connection c = open()) {
            return put(new JSONObject(), new LogIndex(jdbcUrl).catchUp(c, INDEXING_MILLIS));
        }
    }

    private static JSONObject put(JSONObject result, LogIndex.Progress progress) {
        return result.put("indexed", progress.indexed()).put("entries", progress.entries())
                .put("complete", progress.complete());
    }

    /** Every entry of one turn, in the order they were recorded: {@code id}, {@code label}, {@code chars}, {@code head}. */
    JSONObject trace(long session, int number) throws SQLException {
        JSONArray entries = new JSONArray();
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement("""
                SELECT id, label, node_id, CHAR_LENGTH(message) AS chars, SUBSTRING(message, 1, 200) AS head
                FROM logs WHERE session_id = ? AND label LIKE ? ORDER BY id
                """)) {
            ps.setLong(1, session);
            ps.setString(2, "turn" + number + "/%");
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.put(new JSONObject().put("id", rs.getLong("id")).put("label", nz(rs.getString("label")))
                            .put("chars", rs.getLong("chars")).put("head", flat(nz(rs.getString("head")))));
                }
            }
        }
        return new JSONObject().put("entries", entries);
    }

    /** One entry's {@code text}, cut when it is very long, and how many {@code chars} it has. */
    JSONObject entry(long id) throws SQLException {
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(
                "SELECT CHAR_LENGTH(message) AS chars, SUBSTRING(message, 1, " + ENTRY_CHARS + ") AS text FROM logs WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("no entry " + id);
                return new JSONObject().put("chars", rs.getLong("chars")).put("text", nz(rs.getString("text")));
            }
        }
    }

    // ── Text ────────────────────────────────────────────────────────────────

    /** @return the words of a query, in lower case */
    static List<String> words(String query) {
        return Pattern.compile("[\\s\\u3000]+").splitAsStream(nz(query).toLowerCase(Locale.ROOT))
                .filter(w -> !w.isEmpty()).distinct().toList();
    }

    private static boolean containsAll(String text, List<String> words) {
        String lower = text.toLowerCase(Locale.ROOT);
        return words.stream().allMatch(lower::contains);
    }

    /** The row recorded when the turn ended holds the question too, so the longer of the two has everything. */
    private static String longer(String a, String b) {
        return b.length() > a.length() ? b : a;
    }

    private static String questionOf(String text) {
        int answer = text.indexOf(ANSWER);
        String question = answer < 0 ? text : text.substring(0, answer);
        return question.startsWith("QUESTION:\n") ? question.substring("QUESTION:\n".length()) : question;
    }

    private static String answerOf(String text) {
        int answer = text.indexOf(ANSWER);
        return answer < 0 ? "" : text.substring(answer + ANSWER.length());
    }

    /** @return the conversation a session's recorded name stands for; the name itself when it is not a conversation's */
    static String conversationOf(String workflowName) {
        String name = nz(workflowName);
        return name.startsWith(CONVERSATION_PREFIX) ? name.substring(CONVERSATION_PREFIX.length()) : name;
    }

    /** @return the turn an entry's label names, or {@code -1} when it names none */
    static int turnOf(String label) {
        Matcher m = TURN.matcher(nz(label));
        return m.matches() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** @return the text around the first of the words that occurs, on one line */
    static String snippet(String message, List<String> words) {
        // A text can be millions of characters, so it is read no further than the word, and only what is shown is copied.
        Matcher first = Pattern.compile(words.stream().map(Pattern::quote).collect(Collectors.joining("|")),
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(message);
        int at = first.find() ? first.start() : 0;
        int from = Math.max(0, at - SNIPPET_MARGIN);
        int to = Math.min(message.length(), at + SNIPPET_MARGIN);
        return (from > 0 ? "…" : "") + flat(message.substring(from, to)) + (to < message.length() ? "…" : "");
    }

    private static String flat(String text) {
        return text.replaceAll("\\s+", " ").strip();
    }

    private static String text(Timestamp t) {
        return t == null ? "" : t.toLocalDateTime().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
