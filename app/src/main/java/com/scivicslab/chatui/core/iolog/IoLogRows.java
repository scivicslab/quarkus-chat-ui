package com.scivicslab.chatui.core.iolog;

import com.scivicslab.turingworkflow.plugins.logdb.LogEntry;
import com.scivicslab.turingworkflow.plugins.logdb.LogLevel;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the I/O log views read from the {@code logs} table: the rows a view shows, and nothing else.
 *
 * <p>A conversation can hold hundreds of megabytes of message text (one request body is up to some megabytes), so a view
 * that loads the whole session to show a few lines runs out of memory. Each method here asks the database for the rows it
 * needs: by label, by turn number, by id, or the end of a message. Every call opens a short-lived connection of its own
 * and closes it, like {@link IoLogSearch}, so a heavy read never runs on the actor that records the log.</p>
 *
 * <p>The shaping of the rows stays in {@link IoLogView}'s pure functions, which take a {@code List<LogEntry>}; this class
 * only narrows what they are given.</p>
 */
final class IoLogRows {

    /** How many characters of the end of a message are read to find its {@code USAGE:} line. */
    static final int TAIL_CHARS = 1000;

    private static final Pattern ANY_TURN_LABEL = Pattern.compile("turn(\\d+)/.+");

    private static final String COLUMNS = "id, session_id, timestamp, node_id, label, action_name, level, message";

    private final Supplier<Connection> connections;

    /** @param connections opens a connection to the log, or answers {@code null} when logging is off; the caller of a method closes nothing */
    IoLogRows(Supplier<Connection> connections) {
        this.connections = connections;
    }

    /** One query's work on an open connection. */
    @FunctionalInterface
    private interface Work<R> {
        R run(Connection c) throws SQLException;
    }

    private <R> R read(R whenOff, Work<R> work) {
        Connection c = connections.get();
        if (c == null) return whenOff;
        try (c) {
            return work.run(c);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the I/O log: " + e.getMessage(), e);
        }
    }

    private static LogEntry entryOf(ResultSet rs) throws SQLException {
        Timestamp ts = rs.getTimestamp("timestamp");
        String level = rs.getString("level");
        return new LogEntry(rs.getLong("id"), rs.getLong("session_id"), ts == null ? null : ts.toLocalDateTime(),
                rs.getString("node_id"), rs.getString("label"), rs.getString("action_name"),
                level == null ? LogLevel.INFO : LogLevel.valueOf(level), rs.getString("message"), null, null);
    }

    /** The labels a stored row may carry for the one asked for: the {@code prompt-prediction} rows count as {@code prompt-suggestion}. */
    private static List<String> labelsFor(String label) {
        return IoLogView.PROMPT_SUGGESTION_LABEL.equals(label)
                ? List.of(label, IoLogView.LEGACY_PROMPT_PREDICTION_LABEL) : List.of(label);
    }

    private static String in(int n) {
        return "(" + "?,".repeat(n - 1) + "?)";
    }

    /** @return the session's last row with {@code label} (none or one), by id */
    List<LogEntry> latest(long sessionId, String label) {
        List<String> labels = labelsFor(label);
        return read(List.of(), c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS + " FROM logs WHERE session_id = ? AND label IN "
                    + in(labels.size()) + " ORDER BY id DESC LIMIT 1")) {
                ps.setLong(1, sessionId);
                for (int i = 0; i < labels.size(); i++) ps.setString(2 + i, labels.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? List.of(entryOf(rs)) : List.<LogEntry>of();
                }
            }
        });
    }

    /** @return every row of the session with {@code label}, oldest first; for labels whose rows are few and small */
    List<LogEntry> withLabel(long sessionId, String label) {
        List<String> labels = labelsFor(label);
        return read(List.of(), c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS + " FROM logs WHERE session_id = ? AND label IN "
                    + in(labels.size()) + " ORDER BY id")) {
                ps.setLong(1, sessionId);
                for (int i = 0; i < labels.size(); i++) ps.setString(2 + i, labels.get(i));
                return rows(ps);
            }
        });
    }

    /** @return the rows whose label is {@code LIKE pattern}, oldest first; for labels whose rows are small */
    List<LogEntry> labelLike(long sessionId, String pattern) {
        return read(List.of(), c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS
                    + " FROM logs WHERE session_id = ? AND label LIKE ? ORDER BY id")) {
                ps.setLong(1, sessionId);
                ps.setString(2, pattern);
                return rows(ps);
            }
        });
    }

    private static List<LogEntry> rows(PreparedStatement ps) throws SQLException {
        List<LogEntry> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(entryOf(rs));
        }
        return out;
    }

    /**
     * The turn numbers the session's labels name, ascending. Reads the {@code label} column only, never a message.
     *
     * @param kind the labels to count; its group 1 is the turn number. {@code null} counts any {@code turnN/...} label
     */
    TreeSet<Integer> turnNumbers(long sessionId, Pattern kind) {
        Pattern wanted = kind == null ? ANY_TURN_LABEL : kind;
        return read(new TreeSet<>(), c -> {
            TreeSet<Integer> turns = new TreeSet<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT label FROM logs WHERE session_id = ? AND label LIKE 'turn%'")) {
                ps.setLong(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String label = rs.getString(1);
                        if (label == null) continue;
                        Matcher m = wanted.matcher(label);
                        if (m.matches()) turns.add(Integer.parseInt(m.group(1)));
                    }
                }
            }
            return turns;
        });
    }

    /** @return every row of one turn ({@code turnN/...}), oldest first */
    List<LogEntry> ofTurn(long sessionId, int turn) {
        return read(List.of(), c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS
                    + " FROM logs WHERE session_id = ? AND label LIKE ? ORDER BY id")) {
                ps.setLong(1, sessionId);
                ps.setString(2, "turn" + turn + "/%");
                return rows(ps);
            }
        });
    }

    /**
     * The rows of the given turns that carry {@code kinds} ({@code turnN/<kind>}), oldest first. The step rows, whose
     * messages are the large ones, are not among the kinds a caller asks for here.
     */
    List<LogEntry> ofKinds(long sessionId, Iterable<Integer> turns, String... kinds) {
        List<String> labels = new ArrayList<>();
        for (int t : turns) for (String k : kinds) labels.add("turn" + t + "/" + k);
        if (labels.isEmpty()) return List.of();
        return read(List.of(), c -> {
            List<LogEntry> out = new ArrayList<>();
            // A statement of bounded size: the labels go in batches.
            for (int from = 0; from < labels.size(); from += 200) {
                List<String> batch = labels.subList(from, Math.min(labels.size(), from + 200));
                try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS
                        + " FROM logs WHERE session_id = ? AND label IN " + in(batch.size()))) {
                    ps.setLong(1, sessionId);
                    for (int i = 0; i < batch.size(); i++) ps.setString(2 + i, batch.get(i));
                    out.addAll(rows(ps));
                }
            }
            out.sort(Comparator.comparingLong(LogEntry::getId));
            return out;
        });
    }

    /** @return the turn's question row, its conversation row, and its first {@code llm} row: what a list of turns reads a question from */
    List<LogEntry> headRows(long sessionId, int turn) {
        return read(List.of(), c -> {
            List<LogEntry> out = new ArrayList<>(ofKindsOn(c, sessionId, turn));
            try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS
                    + " FROM logs WHERE session_id = ? AND label LIKE ? ORDER BY id LIMIT 1")) {
                ps.setLong(1, sessionId);
                ps.setString(2, "turn" + turn + "/step%/llm");
                out.addAll(rows(ps));
            }
            return out;
        });
    }

    private static List<LogEntry> ofKindsOn(Connection c, long sessionId, int turn) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS
                + " FROM logs WHERE session_id = ? AND label IN (?, ?)")) {
            ps.setLong(1, sessionId);
            ps.setString(2, "turn" + turn + "/question");
            ps.setString(3, "turn" + turn + "/conversation");
            return rows(ps);
        }
    }

    /**
     * Every {@code turnN/stepM/llm} row of the session with only the end of its message, where the {@code USAGE:} line is,
     * oldest first. The body of the request and of the answer is not read into memory.
     */
    List<LogEntry> llmUsage(long sessionId) {
        return read(List.of(), c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id, session_id, timestamp, node_id, label, action_name, level, "
                            + "SUBSTRING(message, GREATEST(1, CHAR_LENGTH(message) - " + TAIL_CHARS + ")) AS message"
                            + " FROM logs WHERE session_id = ? AND label LIKE 'turn%/step%/llm' ORDER BY id")) {
                ps.setLong(1, sessionId);
                return rows(ps);
            }
        });
    }

    /**
     * Hands the session's newest {@code n} {@code llm} rows to {@code each}, oldest first, one at a time: a row is not
     * kept once {@code each} has returned.
     */
    void llmRowsLatest(long sessionId, int n, Consumer<LogEntry> each) {
        if (n <= 0) return;
        read(null, c -> {
            long firstId;
            try (PreparedStatement ps = c.prepareStatement("SELECT id FROM logs WHERE session_id = ? AND label LIKE 'turn%/step%/llm'"
                    + " ORDER BY id DESC LIMIT ?")) {
                ps.setLong(1, sessionId);
                ps.setInt(2, n);
                firstId = -1;
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) firstId = rs.getLong(1);
                }
            }
            if (firstId < 0) return null;
            try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS
                    + " FROM logs WHERE session_id = ? AND id >= ? AND label LIKE 'turn%/step%/llm' ORDER BY id")) {
                ps.setLong(1, sessionId);
                ps.setLong(2, firstId);
                ps.setFetchSize(1);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) each.accept(entryOf(rs));
                }
            }
            return null;
        });
    }

    /** @return how many {@code llm} rows the session holds; reads no message */
    long llmRowCount(long sessionId) {
        return read(0L, c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COUNT(*) FROM logs WHERE session_id = ? AND label LIKE 'turn%/step%/llm'")) {
                ps.setLong(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        });
    }

    /** @return the full message of one row of the session, or {@code ""} when there is none */
    String byId(long sessionId, long logId) {
        return read("", c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT message FROM logs WHERE session_id = ? AND id = ?")) {
                ps.setLong(1, sessionId);
                ps.setLong(2, logId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return "";
                    String m = rs.getString(1);
                    return m == null ? "" : m;
                }
            }
        });
    }

    /** @return the row count per agent ({@code node_id}) */
    Map<String, Long> agentCounts(long sessionId) {
        return read(Map.of(), c -> {
            Map<String, Long> counts = new TreeMap<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT node_id, COUNT(*) FROM logs WHERE session_id = ? GROUP BY node_id")) {
                ps.setLong(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) counts.put(rs.getString(1) == null ? "" : rs.getString(1), rs.getLong(2));
                }
            }
            return counts;
        });
    }

    /**
     * A page of the session's rows, shaped like {@link IoLogView#shape}: the filter and the cap are in the query, and only
     * the first {@link IoLogView#PREVIEW_CHARS} characters of a message and the end where its token counts are come back.
     */
    IoLogView.Page page(long sessionId, IoLogView.Filter f) {
        int limit = f.limit() <= 0 ? IoLogView.DEFAULT_LIMIT : Math.min(f.limit(), IoLogView.MAX_LIMIT);
        LogLevel min = IoLogView.parseLevel(f.level());
        LocalDateTime since = IoLogView.parseTime(f.since());
        LocalDateTime until = IoLogView.parseTime(f.until());
        String q = f.q() == null || f.q().isBlank() ? null : f.q().toLowerCase();
        String label = f.label() == null || f.label().isBlank() ? null : f.label().toLowerCase();
        String agent = f.agent() == null || f.agent().isBlank() ? null : f.agent();
        return read(new IoLogView.Page(List.of(), 0, false), c -> {
            StringBuilder sql = new StringBuilder("SELECT id, timestamp, node_id, label, level, "
                    + "SUBSTRING(message, 1, " + IoLogView.PREVIEW_CHARS + ") AS preview, CHAR_LENGTH(message) AS len, "
                    + "SUBSTRING(message, GREATEST(1, CHAR_LENGTH(message) - " + TAIL_CHARS + ")) AS tail "
                    + "FROM logs WHERE session_id = ?");
            List<Object> args = new ArrayList<>();
            args.add(sessionId);
            if (agent != null) { sql.append(" AND node_id = ?"); args.add(agent); }
            if (label != null) { sql.append(" AND LOCATE(?, LOWER(label)) > 0"); args.add(label); }
            if (min != null) {
                List<String> names = new ArrayList<>();
                for (LogLevel l : LogLevel.values()) if (l.isAtLeast(min)) names.add(l.name());
                sql.append(" AND level IN ").append(in(names.size()));
                args.addAll(names);
            }
            if (q != null) { sql.append(" AND LOCATE(?, LOWER(message)) > 0"); args.add(q); }
            if (since != null) { sql.append(" AND timestamp >= ?"); args.add(Timestamp.valueOf(since)); }
            if (until != null) { sql.append(" AND timestamp <= ?"); args.add(Timestamp.valueOf(until)); }
            sql.append(" ORDER BY timestamp, id LIMIT ?");
            args.add(limit + 1);
            List<IoLogView.Entry> page = new ArrayList<>();
            boolean limited = false;
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (page.size() == limit) { limited = true; break; }
                        Timestamp ts = rs.getTimestamp("timestamp");
                        String lvl = rs.getString("level");
                        LogLevel level = lvl == null ? LogLevel.INFO : LogLevel.valueOf(lvl);
                        String preview = rs.getString("preview");
                        int len = rs.getInt("len");
                        String tail = rs.getString("tail");
                        page.add(new IoLogView.Entry(rs.getLong("id"), String.valueOf(ts == null ? null : ts.toLocalDateTime()),
                                rs.getString("node_id") == null ? "" : rs.getString("node_id"),
                                rs.getString("label") == null ? "" : rs.getString("label"), level.name(), level.getPriority(),
                                preview == null ? "" : preview, len, len > IoLogView.PREVIEW_CHARS,
                                IoLogView.parseTokenCount(tail, "promptTokens="), IoLogView.parseTokenCount(tail, "completionTokens=")));
                    }
                }
            }
            return new IoLogView.Page(page, page.size(), limited);
        });
    }
}
