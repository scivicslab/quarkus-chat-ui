package com.scivicslab.chatui.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scivicslab.chatui.core.rest.ModelUsage;
import com.scivicslab.chatui.core.rest.TokenUsage;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Turns the notifications of one {@code codex app-server} turn into {@link StreamEvent}s
 * ({@code CodexOnAppServer_261229_oo01}).
 *
 * <p>A turn is a sequence of {@code item/started} and {@code item/completed} notifications, with
 * {@code item/…/delta} between them for text that is being written, {@code thread/tokenUsage/updated} after each
 * request to the model, and {@code turn/completed} at the end. An item is a message of the agent, its reasoning, or
 * one of its own tool calls. A tool call becomes a {@code tool_use} and a {@code tool_result} paired by the item's id, so
 * the conversation records them as it records Claude Code's.</p>
 *
 * <p>An object of this class serves one turn: it remembers how much of each text went out as deltas, so that the completed
 * item adds only what was not sent.</p>
 */
class CodexEventParser {

    /** The type of the event that carries the tokens of one request to the model, and the model's window. */
    static final String USAGE = "usage";

    /** The {@link StreamEvent#subtype} of an error that says the model is not one Codex accepts. */
    static final String MODEL_NOT_FOUND = "modelNotFound";

    private static final Logger logger = Logger.getLogger(CodexEventParser.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Characters already sent of each text, by the item's id. */
    private final Map<String, Integer> sent = new HashMap<>();
    /** The message of the agent written last; another one begins a new paragraph. */
    private String lastMessage;
    /** The reasoning written last, with the number of its part; another one begins a new paragraph. */
    private String lastThought;

    /** @return the events of one notification of the turn, in order; empty when it says nothing for the conversation */
    List<StreamEvent> parse(JsonNode notification) {
        String method = notification.path("method").asText("");
        JsonNode params = notification.path("params");
        return switch (method) {
            case "item/agentMessage/delta" -> message(params.path("itemId").asText(""), params.path("delta").asText(""));
            case "item/reasoning/summaryTextDelta" -> thought(params.path("itemId").asText(""),
                    params.path("summaryIndex").asText(""), params.path("delta").asText(""));
            case "item/started" -> started(params.path("item"));
            case "item/completed" -> completed(params.path("item"));
            case "thread/tokenUsage/updated" -> List.of(usage(params.path("tokenUsage")));
            case "error" -> {
                String message = errorMessage(params.path("error"));
                // Codex tries again by itself; the person sees that it does, and the turn has not failed.
                yield params.path("willRetry").asBoolean(false)
                        ? List.of(StreamEvent.text("thinking", "\n" + message + "\n"))
                        : List.of(error(params.path("error"), message));
            }
            case "turn/completed" -> turnCompleted(params.path("turn"));
            default -> {
                logger.finest(() -> "codex notification not used: " + method);
                yield List.of();
            }
        };
    }

    private List<StreamEvent> turnCompleted(JsonNode turn) {
        StreamEvent result = StreamEvent.text("result", turn.path("status").asText("completed"));
        return switch (turn.path("status").asText("")) {
            case "failed" -> List.of(error(turn.path("error"), errorMessage(turn.path("error"))), result);
            case "interrupted" -> List.of(StreamEvent.error("Codex interrupted the turn"), result);
            default -> List.of(result);
        };
    }

    private static StreamEvent error(JsonNode error, String message) {
        String info = error.path("codexErrorInfo").asText("");
        return new StreamEvent("error", message, null, -1, -1, true, null, null, null, null, null, null, null, null,
                info.isEmpty() ? null : info);
    }

    private static String errorMessage(JsonNode error) {
        String message = error.path("message").asText("");
        String details = error.path("additionalDetails").asText("");
        if (message.isBlank()) return details.isBlank() ? "Codex failed without saying why" : details;
        return details.isBlank() || message.contains(details) ? message : message + " (" + details + ")";
    }

    /** The tokens of the last request, split as {@link TokenUsage} splits them, and the window of the model. */
    private static StreamEvent usage(JsonNode usage) {
        JsonNode last = usage.path("last");
        int read = last.path("cachedInputTokens").asInt(0);
        int written = last.path("cacheWriteInputTokens").asInt(0);
        int fresh = Math.max(0, last.path("inputTokens").asInt(0) - read - written);
        return StreamEvent.text(USAGE, null)
                .withUsage(new TokenUsage(fresh, written, read, last.path("outputTokens").asInt(0)))
                .withModelUsage(new ModelUsage(null, usage.path("modelContextWindow").asInt(0), 0));
    }

    private List<StreamEvent> message(String itemId, String text) {
        if (text.isEmpty()) return List.of();
        boolean another = lastMessage != null && !lastMessage.equals(itemId);
        lastMessage = itemId;
        sent.merge(itemId, text.length(), Integer::sum);
        return List.of(StreamEvent.text("assistant", another ? "\n\n" + text : text));
    }

    private List<StreamEvent> thought(String itemId, String part, String text) {
        if (text.isEmpty()) return List.of();
        String key = itemId + "/" + part;
        boolean another = lastThought != null && !lastThought.equals(key);
        lastThought = key;
        sent.merge(itemId, text.length(), Integer::sum);
        return List.of(StreamEvent.text("thinking", another ? "\n\n" + text : text));
    }

    private List<StreamEvent> started(JsonNode item) {
        String type = item.path("type").asText("");
        // The other tool items say what they do only when they are complete, and are reported then.
        return switch (type) {
            case "commandExecution", "mcpToolCall", "collabAgentToolCall" -> List.of(toolUse(item));
            case "contextCompaction" -> List.of(StreamEvent.text("thinking", "\nCodex is compacting the conversation...\n"));
            default -> List.of();
        };
    }

    private List<StreamEvent> completed(JsonNode item) {
        String id = item.path("id").asText("");
        return switch (item.path("type").asText("")) {
            case "agentMessage" -> {
                String text = item.path("text").asText("");
                int already = sent.getOrDefault(id, 0);
                yield text.length() > already ? message(id, text.substring(already)) : List.of();
            }
            case "reasoning" -> sent.containsKey(id) ? List.of() : thought(id, "", joined(item.path("summary")));
            case "plan" -> thought(id, "", item.path("text").asText(""));
            case "commandExecution", "mcpToolCall", "collabAgentToolCall" -> List.of(toolResult(item));
            case "fileChange", "webSearch" -> List.of(toolUse(item), toolResult(item));
            default -> List.of();
        };
    }

    /** @return the {@code tool_use} of an item that is a tool call, or {@code null} for any other item */
    static StreamEvent toolUse(JsonNode item) {
        String id = item.path("id").asText("");
        ObjectNode input = MAPPER.createObjectNode();
        return switch (item.path("type").asText("")) {
            case "commandExecution" -> StreamEvent.toolUse(id, "command_execution",
                    input.put("command", item.path("command").asText("")).toString(), null);
            case "fileChange" -> StreamEvent.toolUse(id, "file_change",
                    input.set("changes", item.path("changes").isArray() ? item.path("changes") : MAPPER.createArrayNode()).toString(), null);
            case "mcpToolCall" -> StreamEvent.toolUse(id, item.path("server").asText("mcp") + "/" + item.path("tool").asText("tool"),
                    item.hasNonNull("arguments") ? item.get("arguments").toString() : "{}", null);
            case "webSearch" -> StreamEvent.toolUse(id, "web_search", webAction(item).toString(), null);
            case "collabAgentToolCall" -> StreamEvent.toolUse(id, "collab/" + item.path("tool").asText("tool"),
                    input.put("prompt", item.path("prompt").asText("")).toString(), null);
            default -> null;
        };
    }

    /** @return the {@code tool_result} of a completed item that is a tool call, or {@code null} for any other item */
    static StreamEvent toolResult(JsonNode item) {
        String id = item.path("id").asText("");
        String status = item.path("status").asText("completed");
        boolean failed = "failed".equals(status) || "declined".equals(status);
        return switch (item.path("type").asText("")) {
            case "commandExecution" -> {
                int exit = item.path("exitCode").asInt(0);
                yield StreamEvent.toolResult(id, item.path("aggregatedOutput").asText("")
                        + (exit != 0 ? "\n(exit code " + exit + ")" : ""), failed || exit != 0, null);
            }
            case "mcpToolCall" -> item.hasNonNull("error")
                    ? StreamEvent.toolResult(id, item.path("error").path("message").asText(item.get("error").toString()), true, null)
                    : StreamEvent.toolResult(id, mcpText(item.path("result")), failed, null);
            // Codex does not report what a search returned, only what was searched for or opened.
            case "webSearch" -> StreamEvent.toolResult(id, "searched: " + webAction(item), false, null);
            case "fileChange", "collabAgentToolCall" -> StreamEvent.toolResult(id, status, failed, null);
            default -> null;
        };
    }

    /** What a web search item did: the query, or the page it opened. */
    private static ObjectNode webAction(JsonNode item) {
        ObjectNode what = MAPPER.createObjectNode();
        String query = item.path("query").asText("");
        if (!query.isBlank()) what.put("query", query);
        String url = item.path("action").path("url").asText("");
        if (!url.isBlank()) what.put("url", url);
        return what;
    }

    private static String mcpText(JsonNode result) {
        StringBuilder text = new StringBuilder();
        for (JsonNode part : result.path("content")) {
            if (!text.isEmpty()) text.append('\n');
            text.append(part.path("text").asText(part.toString()));
        }
        if (!text.isEmpty()) return text.toString();
        return result.isMissingNode() || result.isNull() ? "" : result.toString();
    }

    private static String joined(JsonNode parts) {
        StringBuilder text = new StringBuilder();
        for (JsonNode part : parts) {
            if (!text.isEmpty()) text.append("\n\n");
            text.append(part.asText(""));
        }
        return text.toString();
    }
}
