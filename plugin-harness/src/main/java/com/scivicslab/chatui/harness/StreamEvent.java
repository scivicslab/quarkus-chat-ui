package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.core.rest.ModelUsage;
import com.scivicslab.chatui.core.rest.TokenUsage;

import java.util.List;

/**
 * One parsed event from a CLI harness's stream-json output ({@code CliHarnessProvider_260912_oo01}).
 *
 * @param type       the event type ("assistant", "thinking", "tool_use", "tool_result", "system",
 *                   "result", "error", "prompt", ...)
 * @param content    the text content of the event, may be {@code null}; for {@code tool_use} the
 *                   tool's input as JSON text, for {@code tool_result} the result text
 * @param sessionId  the CLI session id, when the event carries one
 * @param costUsd    the accumulated cost in USD, or {@code -1} if unavailable
 * @param durationMs the turn duration in milliseconds, or {@code -1} if unavailable
 * @param isError    whether this event represents an error (or a failed tool result)
 * @param rawJson    the original JSON line from the CLI output
 * @param promptId   identifier of an interactive prompt, for {@code prompt} events
 * @param promptType kind of interactive prompt ("permission", "ask_user", "exit_plan_mode")
 * @param options    selectable answers of an interactive prompt
 * @param toolName   the harness's tool name, for {@code tool_use} events
 * @param toolUseId  identifier pairing a {@code tool_use} with its {@code tool_result}
 * @param usage      the tokens of the model request, on the first event of an {@code assistant} line
 *                   and on {@code result}; {@code null} elsewhere
 * @param modelUsage the resolved model and its limits, from the {@code modelUsage} of a {@code result} line;
 *                   {@code null} elsewhere, and when the CLI reports none
 * @param subtype    the {@code subtype} of a {@code system} line ("init", "commands_changed", "status", ...);
 *                   {@code null} elsewhere
 */
public record StreamEvent(
    String type,
    String content,
    String sessionId,
    double costUsd,
    long durationMs,
    boolean isError,
    String rawJson,
    String promptId,
    String promptType,
    List<String> options,
    String toolName,
    String toolUseId,
    TokenUsage usage,
    ModelUsage modelUsage,
    String subtype
) {

    /** Event without a {@code system} subtype. */
    public StreamEvent(String type, String content, String sessionId, double costUsd, long durationMs,
                       boolean isError, String rawJson, String promptId, String promptType,
                       List<String> options, String toolName, String toolUseId, TokenUsage usage,
                       ModelUsage modelUsage) {
        this(type, content, sessionId, costUsd, durationMs, isError, rawJson, promptId, promptType, options,
                toolName, toolUseId, usage, modelUsage, null);
    }

    /** Event without the resolved model's limits. */
    public StreamEvent(String type, String content, String sessionId, double costUsd, long durationMs,
                       boolean isError, String rawJson, String promptId, String promptType,
                       List<String> options, String toolName, String toolUseId, TokenUsage usage) {
        this(type, content, sessionId, costUsd, durationMs, isError, rawJson, promptId, promptType, options,
                toolName, toolUseId, usage, null);
    }

    /** Event without token usage. */
    public StreamEvent(String type, String content, String sessionId, double costUsd, long durationMs,
                       boolean isError, String rawJson, String promptId, String promptType,
                       List<String> options, String toolName, String toolUseId) {
        this(type, content, sessionId, costUsd, durationMs, isError, rawJson, promptId, promptType, options,
                toolName, toolUseId, null);
    }

    /** @return this event carrying the given token usage */
    public StreamEvent withUsage(TokenUsage usage) {
        return new StreamEvent(type, content, sessionId, costUsd, durationMs, isError, rawJson, promptId, promptType,
                options, toolName, toolUseId, usage, modelUsage, subtype);
    }

    /** @return this event carrying the resolved model and its limits */
    public StreamEvent withModelUsage(ModelUsage modelUsage) {
        return new StreamEvent(type, content, sessionId, costUsd, durationMs, isError, rawJson, promptId, promptType,
                options, toolName, toolUseId, usage, modelUsage, subtype);
    }

    /** A {@code system} line of the given subtype. */
    public static StreamEvent system(String subtype, String content, String sessionId, String rawJson) {
        return new StreamEvent("system", content, sessionId, -1, -1, false, rawJson, null, null, null, null, null,
                null, null, subtype);
    }

    /**
     * @return whether this event only informs between turns (a {@code system} line other than {@code init},
     *         or a {@code rate_limit_event}), as opposed to an event the CLI writes inside a turn
     */
    public boolean isNotice() {
        return ("system".equals(type) && !"init".equals(subtype)) || "rate_limit_event".equals(type);
    }

    /** Plain event without prompt or tool fields. */
    public StreamEvent(String type, String content, String sessionId,
                       double costUsd, long durationMs, boolean isError, String rawJson) {
        this(type, content, sessionId, costUsd, durationMs, isError, rawJson, null, null, null, null, null);
    }

    /** Text event of the given type with no session, cost or raw line. */
    public static StreamEvent text(String type, String content) {
        return new StreamEvent(type, content, null, -1, -1, false, null);
    }

    /** Turn-end event. */
    public static StreamEvent result(String sessionId, double costUsd, long durationMs) {
        return new StreamEvent("result", null, sessionId, costUsd, durationMs, false, null);
    }

    /** Error event with the given message. */
    public static StreamEvent error(String message) {
        return new StreamEvent("error", message, null, -1, -1, true, null);
    }

    /** Interactive prompt (permission dialog, question to the user, plan approval). */
    public static StreamEvent prompt(String promptId, String content,
                                     String promptType, List<String> options, String rawJson) {
        return new StreamEvent("prompt", content, null, -1, -1, false, rawJson,
                               promptId, promptType, options, null, null);
    }

    /** A tool call the harness made inside the turn. */
    public static StreamEvent toolUse(String toolUseId, String toolName, String inputJson, String rawJson) {
        return new StreamEvent("tool_use", inputJson, null, -1, -1, false, rawJson,
                               null, null, null, toolName, toolUseId);
    }

    /** The harness's result for an earlier {@link #toolUse}. */
    public static StreamEvent toolResult(String toolUseId, String content, boolean isError, String rawJson) {
        return new StreamEvent("tool_result", content, null, -1, -1, isError, rawJson,
                               null, null, null, null, toolUseId);
    }

    /**
     * The harness withdrew the response it had streamed and asked the model to answer again.
     *
     * @param retractedUuids the withdrawn messages' ids, comma-separated, or {@code null} when none were named
     */
    /**
     * A call the CLI made to a tool of chat-ui's MCP server, parked until the conversation answers it
     * ({@link CliProcess#park}). Not from the CLI's output: put into the turn's events by the MCP request.
     */
    public static StreamEvent parkedCall(String callId, String toolName, String argumentsJson) {
        return new StreamEvent(PARKED_CALL, argumentsJson, null, -1, -1, false, null,
                               null, null, null, toolName, callId);
    }

    /** The type of a {@link #parkedCall} event. */
    public static final String PARKED_CALL = "parked_call";

    /**
     * The type of the event that takes back text passed on piece by piece: the connection to the model broke before
     * the text was complete. {@code content} is that text.
     */
    public static final String TEXT_WITHDRAWN = "text_withdrawn";

    public static StreamEvent retraction(String retractedUuids, String rawJson) {
        return new StreamEvent("retraction", retractedUuids, null, -1, -1, false, rawJson);
    }

    /** @return {@code true} if {@code content} is non-null and non-empty */
    public boolean hasContent() {
        return content != null && !content.isEmpty();
    }

    /** @return {@code true} if this is an interactive prompt */
    public boolean isPrompt() {
        return "prompt".equals(type);
    }
}
