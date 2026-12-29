package com.scivicslab.chatui.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scivicslab.chatui.core.provider.PersistedLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Reads one Codex conversation's history back from what Codex keeps of its thread, for {@code get_chat_log} after a restart
 * ({@code GetChatLogReadsPersistedHistory_261119_oo01}, {@code CodexOnAppServer_261229_oo01}).
 *
 * <p>The thread id is the {@code sessionId=} line of chat-ui's session file for the conversation. The items are asked of a
 * {@code codex app-server} started for this alone, newest first and page by page, with {@code thread/items/list}, which
 * reads a thread without opening it.</p>
 */
final class CodexThreadLog {

    /** The {@code source} every entry read here is shown with. */
    static final String SOURCE = "history:codex";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long ANSWER_MS = 30_000;
    private static final int PAGE = 100;
    /** At most this many items are looked through, also when no limit is given. */
    private static final int MOST_ITEMS = 5_000;

    private final Path sessionFile;
    private final HarnessLaunch launch;

    /**
     * @param sessionFile the conversation's session file, {@code sessionId=...} on one of its lines
     * @param launch      how the app-server is started
     */
    CodexThreadLog(Path sessionFile, HarnessLaunch launch) {
        this.sessionFile = sessionFile;
        this.launch = launch;
    }

    /**
     * @param limit  how many entries at most
     * @param before epoch milliseconds; only entries stamped earlier
     * @return the newest entries, oldest first; never {@code null}, and an exception is never thrown
     */
    PersistedLog read(int limit, long before) {
        try {
            if (!Files.isRegularFile(sessionFile)) {
                return PersistedLog.none(SOURCE, "no Codex session file for this conversation (" + sessionFile + ")");
            }
            String threadId = threadIdIn(sessionFile);
            if (threadId == null) return PersistedLog.none(SOURCE, "the session file " + sessionFile + " holds no thread id");
            CodexAppServer server = CodexAppServer.start(launch, notification -> { }, () -> { });
            try {
                server.initialize(ANSWER_MS);
                return new PersistedLog(SOURCE, entries(server, threadId, limit, before), null);
            } finally {
                server.stop();
            }
        } catch (Exception e) {
            return PersistedLog.none(SOURCE, "the Codex thread could not be read: " + e.getMessage());
        }
    }

    private static String threadIdIn(Path file) throws IOException {
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.startsWith("sessionId=") && line.length() > "sessionId=".length()) return line.substring("sessionId=".length()).trim();
        }
        return null;
    }

    private static List<PersistedLog.Entry> entries(CodexAppServer server, String threadId, int limit, long before)
            throws IOException {
        Deque<PersistedLog.Entry> found = new ArrayDeque<>();
        String cursor = null;
        for (int seen = 0; seen < MOST_ITEMS; seen += PAGE) {
            ObjectNode params = MAPPER.createObjectNode().put("threadId", threadId).put("limit", PAGE).put("sortDirection", "desc");
            if (cursor != null) params.put("cursor", cursor);
            JsonNode page = server.call("thread/items/list", params, ANSWER_MS);
            for (JsonNode listed : page.path("data")) {
                List<PersistedLog.Entry> ofItem = entriesOf(listed);
                for (int i = ofItem.size() - 1; i >= 0; i--) {
                    if (ofItem.get(i).time() >= before) continue;
                    found.addFirst(ofItem.get(i));
                    if (limit > 0 && found.size() == limit) return List.copyOf(found);
                }
            }
            cursor = page.path("nextCursor").asText("");
            if (cursor.isEmpty() || page.path("nextCursor").isNull()) break;
        }
        return List.copyOf(found);
    }

    /** @return the entries of one listed item, oldest first; none for an item that is neither a message nor a tool call */
    static List<PersistedLog.Entry> entriesOf(JsonNode listed) {
        JsonNode item = listed.path("item");
        long started = listed.path("startedAtMs").asLong(listed.path("completedAtMs").asLong(0));
        long completed = listed.path("completedAtMs").asLong(started);
        switch (item.path("type").asText("")) {
            case "userMessage" -> {
                StringBuilder text = new StringBuilder();
                for (JsonNode part : item.path("content")) {
                    if (!part.path("type").asText("").equals("text")) continue;
                    if (!text.isEmpty()) text.append('\n');
                    text.append(part.path("text").asText(""));
                }
                return List.of(new PersistedLog.Entry(started, "user", text.toString()));
            }
            case "agentMessage" -> {
                return List.of(new PersistedLog.Entry(completed, "assistant", item.path("text").asText("")));
            }
            default -> {
                List<PersistedLog.Entry> call = new ArrayList<>();
                StreamEvent use = CodexEventParser.toolUse(item);
                if (use != null) {
                    call.add(new PersistedLog.Entry(started, "tool_use", use.toolName() + " " + use.content()));
                    call.add(new PersistedLog.Entry(completed, "tool_result", CodexEventParser.toolResult(item).content()));
                }
                return call;
            }
        }
    }
}
