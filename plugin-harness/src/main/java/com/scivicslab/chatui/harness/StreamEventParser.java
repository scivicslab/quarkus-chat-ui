package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.core.rest.ModelUsage;
import com.scivicslab.chatui.core.rest.TokenUsage;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Parses one stream-json line from Claude Code into {@link StreamEvent}s
 * ({@code CliHarnessProvider_260912_oo01}).
 *
 * <p>One line may hold several content blocks — text, thinking, tool_use — and each becomes its
 * own event, so a tool call the harness makes is never lost behind the text that accompanied it.
 * The tool_use block's whole input and the tool_result block's whole content are kept: they are
 * what the conversation records to the I/O log.</p>
 *
 * <p>With {@code --include-partial-messages} the CLI also writes {@code stream_event} lines, which carry text and
 * thinking piece by piece, and still writes the whole of each block in an {@code assistant} line when the block is
 * complete. The pieces become the events, and the {@code assistant} line then gives only what no piece carried. For
 * that the parser remembers the message being streamed, so one parser reads the output of one CLI, in order.</p>
 */
public class StreamEventParser {

    private static final Logger logger = Logger.getLogger(StreamEventParser.class.getName());

    /** One text or thinking block of the message being streamed: the pieces passed on, and whether it is complete. */
    private static final class Block {
        final int index;
        final String kind;
        final StringBuilder passedOn = new StringBuilder();
        boolean complete;
        Block(int index, String kind) { this.index = index; this.kind = kind; }
    }

    /** The id of the message being streamed, or {@code null} when none is. */
    private String streamedId;
    /** The text and thinking blocks of that message so far. */
    private final List<Block> streamed = new ArrayList<>();

    /**
     * Parses a single JSON line from the CLI stream.
     *
     * @param jsonLine a raw JSON string from the CLI stdout
     * @return the events on that line, in order; empty if the line is blank; a single error event
     *         if the line is not JSON
     */
    public List<StreamEvent> parse(String jsonLine) {
        if (jsonLine == null || jsonLine.isBlank()) return List.of();
        try {
            JSONObject json = new JSONObject(jsonLine);
            String type = json.optString("type", "unknown");
            return switch (type) {
                case "system" -> {
                    // A process starts, or a turn does: nothing is being streamed.
                    if ("init".equals(json.optString("subtype"))) forgetStreamed();
                    yield List.of(parseSystem(json, jsonLine));
                }
                case "stream_event" -> parsePiece(json);
                case "assistant" -> parseAssistant(json, jsonLine);
                case "user" -> parseUser(json, jsonLine);
                case "result" -> {
                    forgetStreamed();   // an interrupted turn may leave a message without its end
                    yield parseResult(json, jsonLine);
                }
                case "error" -> List.of(parseError(json, jsonLine));
                // The CLI's answer to a control request, such as the interrupt at the end of a turn: nothing to show.
                case "control_response" -> List.of();
                case "rate_limit_event" -> List.of(new StreamEvent("rate_limit_event", null, null, -1, -1, false, jsonLine));
                default -> {
                    logger.warning("Unknown CLI event type: " + type + " | " + jsonLine);
                    yield List.of(new StreamEvent(type, null, null, -1, -1, false, jsonLine));
                }
            };
        } catch (Exception e) {
            return List.of(StreamEvent.error("Failed to parse JSON: " + e.getMessage()));
        }
    }

    /**
     * One {@code stream_event} line: the model's own streaming event, as the CLI received it. A piece of text or
     * thinking is an event at once. A subagent's pieces are not used: several subagents write at the same time, and
     * their complete messages are passed on as they always were.
     */
    private List<StreamEvent> parsePiece(JSONObject json) {
        JSONObject event = json.optJSONObject("event");
        if (event == null || ofSubagent(json)) return List.of();
        int index = event.optInt("index", 0);
        switch (event.optString("type")) {
            case "message_start" -> {
                List<StreamEvent> withdrawn = withdrawFrom(firstIncomplete());
                forgetStreamed();
                JSONObject message = event.optJSONObject("message");
                streamedId = message == null ? null : message.optString("id", null);
                return withdrawn;
            }
            case "content_block_start" -> {
                JSONObject block = event.optJSONObject("content_block");
                String kind = block == null ? "" : block.optString("type");
                if (!"text".equals(kind) && !"thinking".equals(kind)) return List.of();
                streamed.add(new Block(index, kind));
                return passOn(index, block.optString(kind, ""));
            }
            case "content_block_delta" -> {
                JSONObject delta = event.optJSONObject("delta");
                if (delta == null) return List.of();
                return switch (delta.optString("type")) {
                    case "text_delta" -> passOn(index, delta.optString("text", ""));
                    case "thinking_delta" -> passOn(index, delta.optString("thinking", ""));
                    default -> List.of();
                };
            }
            case "message_stop" -> {
                // The connection to the model broke: the blocks from this index on are not part of the answer.
                JSONObject abandoned = json.optJSONObject("abandoned_blocks");
                return abandoned == null ? List.of() : withdrawFrom(abandoned.optInt("from_block_index", 0));
            }
            default -> { return List.of(); }
        }
    }

    private static boolean ofSubagent(JSONObject json) {
        return !json.optString("parent_tool_use_id", "").isEmpty();
    }

    private void forgetStreamed() {
        streamedId = null;
        streamed.clear();
    }

    private List<StreamEvent> passOn(int index, String piece) {
        if (piece.isEmpty()) return List.of();
        for (Block block : streamed) {
            if (block.index != index) continue;
            block.passedOn.append(piece);
            return List.of(StreamEvent.text("text".equals(block.kind) ? "assistant" : "thinking", piece));
        }
        return List.of();
    }

    /** @return the index of the first block whose complete form has not come, or a number above every index */
    private int firstIncomplete() {
        for (Block block : streamed) if (!block.complete) return block.index;
        return Integer.MAX_VALUE;
    }

    /** Forgets the streamed blocks from {@code index} on; the text they had passed on is withdrawn. */
    private List<StreamEvent> withdrawFrom(int index) {
        StringBuilder text = new StringBuilder();
        for (Block block : streamed) {
            if (block.index >= index && "text".equals(block.kind)) text.append(block.passedOn);
        }
        streamed.removeIf(block -> block.index >= index);
        return text.isEmpty() ? List.of() : List.of(StreamEvent.text(StreamEvent.TEXT_WITHDRAWN, text.toString()));
    }

    /**
     * What a complete block of an {@code assistant} line adds to the pieces already passed on: nothing when they were
     * its whole text, all of it when the block was not streamed.
     */
    private String notYetPassedOn(boolean ofStreamed, String kind, String whole) {
        if (!ofStreamed) return whole;
        for (Block block : streamed) {
            if (block.complete || !block.kind.equals(kind)) continue;
            block.complete = true;
            String passed = block.passedOn.toString();
            if (!whole.startsWith(passed)) return "";
            block.passedOn.append(whole, passed.length(), whole.length());
            return whole.substring(passed.length());
        }
        return whole;
    }

    private StreamEvent parseSystem(JSONObject json, String rawJson) {
        String subtype = json.optString("subtype", "");
        String sessionId = json.optString("session_id", null);

        if ("permission_request".equals(subtype)) {
            return parsePermissionRequest(json, rawJson);
        }

        String model = json.optString("model", "");
        String content = "init".equals(subtype)
                ? "Session initialized" + (model.isEmpty() ? "" : " (model: " + model + ")")
                : json.optString("message", json.optString("content", subtype));
        return StreamEvent.system(subtype, content, sessionId, rawJson);
    }

    private StreamEvent parsePermissionRequest(JSONObject json, String rawJson) {
        String toolUseId = json.optString("tool_use_id", UUID.randomUUID().toString());
        String toolName = json.optString("tool_name", "unknown tool");

        String message = json.optString("message", "");
        if (message.isBlank()) {
            JSONObject toolInput = json.optJSONObject("tool_input");
            if (toolInput != null && "Write".equals(toolName)) {
                message = "Allow Claude to write: " + toolInput.optString("file_path", "(unknown file)");
            } else if (toolInput != null && "Edit".equals(toolName)) {
                message = "Allow Claude to edit: " + toolInput.optString("file_path", "(unknown file)");
            } else if (toolInput != null && "Bash".equals(toolName)) {
                message = "Allow Claude to run: " + toolInput.optString("command", "(command)");
            } else {
                message = "Allow Claude to use the " + toolName + " tool?";
            }
        }

        List<String> options = new ArrayList<>();
        JSONArray optionsArray = json.optJSONArray("options");
        if (optionsArray != null && optionsArray.length() > 0) {
            for (int i = 0; i < optionsArray.length(); i++) {
                Object opt = optionsArray.opt(i);
                if (opt instanceof JSONObject optObj) {
                    options.add(optObj.optString("label", optObj.optString("value", opt.toString())));
                } else {
                    options.add(String.valueOf(opt));
                }
            }
        } else {
            options.add("Yes");
            options.add("Yes, don't ask again");
            options.add("No");
        }

        logger.info("Permission request for tool: " + toolName + " (id=" + toolUseId + ")");
        return StreamEvent.prompt(toolUseId, message, "permission", options, rawJson);
    }

    /**
     * One event per content block. Text and thinking blocks are each merged into one event of
     * their kind, so a message whose text arrived as several blocks still reads as one; tool_use
     * blocks stay separate, one call each.
     */
    private List<StreamEvent> parseAssistant(JSONObject json, String rawJson) {
        JSONObject message = json.optJSONObject("message");
        if (message == null) {
            return List.of(new StreamEvent("assistant", json.optString("content", ""), null, -1, -1, false, rawJson));
        }
        JSONArray contentArray = message.optJSONArray("content");
        if (contentArray == null || contentArray.length() == 0) {
            return List.of(new StreamEvent("assistant", "", null, -1, -1, false, rawJson));
        }

        boolean ofStreamed = !ofSubagent(json) && streamedId != null && streamedId.equals(message.optString("id"));
        List<StreamEvent> withdrawn = List.of();
        if (!ofSubagent(json) && !ofStreamed) {
            // Another message in place of the one that was being streamed: its unfinished block is not coming.
            withdrawn = withdrawFrom(firstIncomplete());
        }
        StringBuilder textBuilder = new StringBuilder();
        StringBuilder thinkingBuilder = new StringBuilder();
        List<StreamEvent> toolEvents = new ArrayList<>();

        for (int i = 0; i < contentArray.length(); i++) {
            JSONObject block = contentArray.optJSONObject(i);
            if (block == null) continue;
            switch (block.optString("type", "")) {
                case "text" -> textBuilder.append(notYetPassedOn(ofStreamed, "text", block.optString("text", "")));
                case "thinking" -> thinkingBuilder.append(
                        notYetPassedOn(ofStreamed, "thinking", block.optString("thinking", "")));
                case "tool_use" -> {
                    String toolName = block.optString("name", "");
                    if ("AskUserQuestion".equals(toolName)) {
                        toolEvents.add(parseEmbeddedAskUser(block, rawJson));
                    } else if ("ExitPlanMode".equals(toolName)) {
                        toolEvents.add(parseExitPlanMode(block, rawJson));
                    } else {
                        String id = block.optString("id", UUID.randomUUID().toString());
                        JSONObject input = block.optJSONObject("input");
                        toolEvents.add(StreamEvent.toolUse(id, toolName,
                                input == null ? "{}" : input.toString(), rawJson));
                    }
                }
                default -> { }
            }
        }

        List<StreamEvent> events = new ArrayList<>();
        if (!thinkingBuilder.isEmpty()) {
            events.add(new StreamEvent("thinking", thinkingBuilder.toString(), null, -1, -1, false, rawJson));
        }
        if (!textBuilder.isEmpty()) {
            events.add(new StreamEvent("assistant", textBuilder.toString(), null, -1, -1, false, rawJson));
        }
        events.addAll(toolEvents);
        if (events.isEmpty()) {
            events.add(new StreamEvent("assistant", "", null, -1, -1, false, rawJson));
        }
        // The line's usage is the model request's, so it rides on the line's first event only.
        TokenUsage usage = readUsage(message.optJSONObject("usage"));
        if (usage != null) events.set(0, events.get(0).withUsage(usage));
        events.addAll(0, withdrawn);
        return events;
    }

    /**
     * Reads the {@code modelUsage} object of a {@code result} line: one entry per model the turn used, keyed by the
     * resolved model id, each with {@code contextWindow} and {@code maxOutputTokens}. A turn that used several models
     * (a subagent on a smaller one) is reported as the model that took the most tokens.
     *
     * @return the resolved model and its limits, or {@code null} when {@code modelUsage} is absent or empty
     */
    static ModelUsage readModelUsage(JSONObject modelUsage) {
        if (modelUsage == null) return null;
        String best = null;
        long bestTokens = -1;
        for (String id : modelUsage.keySet()) {
            JSONObject entry = modelUsage.optJSONObject(id);
            if (entry == null) continue;
            long tokens = (long) entry.optInt("inputTokens", 0) + entry.optInt("outputTokens", 0)
                    + entry.optInt("cacheReadInputTokens", 0) + entry.optInt("cacheCreationInputTokens", 0);
            if (tokens > bestTokens) { best = id; bestTokens = tokens; }
        }
        if (best == null) return null;
        JSONObject entry = modelUsage.getJSONObject(best);
        return new ModelUsage(best, entry.optInt("contextWindow", 0), entry.optInt("maxOutputTokens", 0));
    }

    /**
     * Reads a stream-json {@code usage} object.
     *
     * @return the four counts, or {@code null} when {@code usage} is absent
     */
    static TokenUsage readUsage(JSONObject usage) {
        if (usage == null) return null;
        return new TokenUsage(usage.optInt("input_tokens", 0),
                usage.optInt("cache_creation_input_tokens", 0),
                usage.optInt("cache_read_input_tokens", 0),
                usage.optInt("output_tokens", 0));
    }

    /**
     * A {@code user} line is how the CLI reports tool results (and permission denials): one
     * {@code tool_result} block per call, each becoming its own event with its whole content.
     */
    private List<StreamEvent> parseUser(JSONObject json, String rawJson) {
        List<StreamEvent> events = new ArrayList<>();
        JSONObject message = json.optJSONObject("message");
        if (isRetractionNotice(json, message)) {
            return List.of(StreamEvent.retraction(retractedUuids(json), rawJson));
        }
        if (message != null && message.opt("content") instanceof String text) {
            return parseUserText(text, rawJson);
        }
        if (message != null) {
            JSONArray content = message.optJSONArray("content");
            if (content != null) {
                for (int i = 0; i < content.length(); i++) {
                    JSONObject item = content.optJSONObject(i);
                    if (item != null && "tool_result".equals(item.optString("type"))) {
                        boolean isError = item.optBoolean("is_error", false);
                        String toolUseId = item.optString("tool_use_id", null);
                        events.add(StreamEvent.toolResult(toolUseId, toolResultText(item), isError, rawJson));
                    }
                }
            }
        }
        if (!events.isEmpty()) return events;
        // Older CLI versions: a top-level tool_use_result field, without an id to pair on.
        JSONObject toolResult = json.optJSONObject("tool_use_result");
        if (toolResult != null) {
            return List.of(StreamEvent.toolResult(null, toolResult.toString(), false, rawJson));
        }
        return List.of(new StreamEvent("tool_result", null, null, -1, -1, false, rawJson));
    }

    /** The first words of the line the CLI writes when it withdraws a response and asks the model to try again. */
    static final String RETRY_NOTICE = "The previous response failed to produce a valid tool call";

    /**
     * Whether a {@code user} line is the CLI withdrawing the response it just streamed and asking the
     * model to answer again (seen in the CLI's own session record as a meta line naming the withdrawn
     * messages in {@code retractedMessageUuids}, with {@link #RETRY_NOTICE} as its text; the line it streams spells
     * the field {@code retracted_message_uuids}). The withdrawn
     * response was already streamed as {@code assistant} lines, so only this line tells the reader to
     * forget it. The feedback of a Stop hook is such a line too: the hook refused the answer that had just
     * ended, and the model writes its answer again.
     */
    private static boolean isRetractionNotice(JSONObject json, JSONObject message) {
        if (retractedUuids(json) != null || isStopHookFeedback(json)) return true;
        if (message == null) return false;
        Object content = message.opt("content");
        if (content instanceof String s) return s.stripLeading().startsWith(RETRY_NOTICE);
        if (content instanceof JSONArray blocks) {
            for (int i = 0; i < blocks.length(); i++) {
                JSONObject block = blocks.optJSONObject(i);
                if (block != null && "text".equals(block.optString("type"))
                        && block.optString("text", "").stripLeading().startsWith(RETRY_NOTICE)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether the line is what a Stop hook told the model ({@code hook_feedback} in the lines the CLI streams,
     * {@code hookFeedback} in its session record). A subagent's line says nothing about this conversation's answer.
     */
    private static boolean isStopHookFeedback(JSONObject json) {
        JSONObject feedback = json.optJSONObject("hook_feedback");
        if (feedback == null) feedback = json.optJSONObject("hookFeedback");
        return feedback != null && "Stop".equals(feedback.optString("event")) && !ofSubagent(json);
    }

    /** @return the withdrawn messages' ids, comma-separated, or {@code null} when the line names none */
    private static String retractedUuids(JSONObject json) {
        JSONArray named = json.optJSONArray("retracted_message_uuids");
        if (named == null) named = json.optJSONArray("retractedMessageUuids");
        if (named == null || named.isEmpty()) return null;
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < named.length(); i++) ids.add(named.optString(i));
        return String.join(",", ids);
    }

    /** The type of the event that carries what a command of the CLI printed. */
    static final String LOCAL_COMMAND_OUTPUT = "local_command_output";

    private static final java.util.regex.Pattern LOCAL_COMMAND_STDOUT = java.util.regex.Pattern.compile(
            "<local-command-stdout>(.*?)</local-command-stdout>", java.util.regex.Pattern.DOTALL);

    /**
     * A {@code user} line whose content is a plain string, which is what the CLI writes while it
     * carries out one of its own slash commands. {@code /compact} writes two: the summary it
     * continues the conversation from, which is the CLI's own business and is dropped, and the
     * command's printed answer, wrapped in {@code <local-command-stdout>}, which is shown.
     */
    private List<StreamEvent> parseUserText(String text, String rawJson) {
        java.util.regex.Matcher m = LOCAL_COMMAND_STDOUT.matcher(text);
        if (!m.find()) return List.of();
        String printed = m.group(1).trim();
        if (printed.isEmpty()) return List.of();
        return List.of(new StreamEvent(LOCAL_COMMAND_OUTPUT, printed, null, -1, -1, false, rawJson));
    }

    /**
     * The text of a tool_result block. Its {@code content} is either a string or an array of
     * content blocks, of which the text blocks are joined.
     */
    static String toolResultText(JSONObject toolResultBlock) {
        Object content = toolResultBlock.opt("content");
        if (content == null) return "";
        if (content instanceof String s) return s;
        if (content instanceof JSONArray arr) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject part = arr.optJSONObject(i);
                if (part == null) {
                    sb.append(String.valueOf(arr.opt(i)));
                } else if ("text".equals(part.optString("type"))) {
                    sb.append(part.optString("text", ""));
                } else {
                    sb.append(part.toString());
                }
                if (i < arr.length() - 1) sb.append('\n');
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    /**
     * A turn's {@code result} line. A failed one ({@code is_error}: the turn failed, ran out of turns, or was
     * interrupted) is an {@code error} event with the message, then a {@code result} event with no text: the result
     * is still the end of the turn, and the reader and {@link CliProcess#sendPrompt} wait for it.
     */
    private List<StreamEvent> parseResult(JSONObject json, String rawJson) {
        String sessionId = json.optString("session_id", null);
        double costUsd = json.optDouble("total_cost_usd", -1);
        long durationMs = json.optLong("duration_ms", -1);
        boolean isError = json.optBoolean("is_error", false);
        if (isError) {
            return List.of(new StreamEvent("error", resultErrorText(json), sessionId, costUsd, durationMs, true, rawJson),
                    new StreamEvent("result", null, sessionId, costUsd, durationMs, true, rawJson));
        }
        // Carry the final text so the dispatcher can fall back to it when the CLI emitted
        // no assistant event for this turn.
        String finalText = json.optString("result", "");
        return List.of(new StreamEvent("result", finalText.isEmpty() ? null : finalText,
                sessionId, costUsd, durationMs, false, rawJson).withUsage(readUsage(json.optJSONObject("usage")))
                .withModelUsage(readModelUsage(json.optJSONObject("modelUsage"))));
    }

    /**
     * The message of a failed {@code result} line. The CLI puts it in {@code result} for a turn that
     * ran and failed, and in the {@code errors} array, with {@code result} absent, for one that never
     * started -- {@code --resume} naming a session it no longer has is one. Reading only
     * {@code result} turned the latter into "Unknown error", which also hid it from the stale-session
     * retry in {@link ClaudeCodeProvider}.
     */
    static String resultErrorText(JSONObject json) {
        String result = json.optString("result", "");
        if (!result.isBlank()) return result;
        JSONArray errors = json.optJSONArray("errors");
        if (errors != null && !errors.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < errors.length(); i++) {
                if (i > 0) sb.append('\n');
                sb.append(String.valueOf(errors.opt(i)));
            }
            return sb.toString();
        }
        String subtype = json.optString("subtype", "");
        return subtype.isBlank() ? "Unknown error" : "Unknown error (" + subtype + ")";
    }

    private StreamEvent parseError(JSONObject json, String rawJson) {
        JSONObject errorObj = json.optJSONObject("error");
        if (errorObj != null) {
            return new StreamEvent("error", errorObj.optString("message", "Unknown error"), null, -1, -1, true, rawJson);
        }
        return new StreamEvent("error", json.optString("error", json.optString("message", "Unknown error")),
                null, -1, -1, true, rawJson);
    }

    /**
     * Parses an {@code ExitPlanMode} tool_use block into an interactive plan-approval prompt. In
     * stream-json mode the CLI does not block for approval — it auto-denies the tool with an
     * "Exit plan mode?" tool_result and ends the turn — so the plan text is surfaced as a prompt.
     */
    private StreamEvent parseExitPlanMode(JSONObject toolUseBlock, String rawJson) {
        String id = toolUseBlock.optString("id", UUID.randomUUID().toString());
        JSONObject input = toolUseBlock.optJSONObject("input");
        String plan = input != null
                ? input.optString("plan", input.optString("summary", ""))
                : "";
        if (plan.isBlank()) plan = "Claude has finished planning. Proceed with the plan?";
        List<String> options = new ArrayList<>();
        options.add("Yes, proceed");
        options.add("No, keep planning");
        logger.info("ExitPlanMode prompt (id=" + id + ")");
        return StreamEvent.prompt(id, plan, "exit_plan_mode", options, rawJson);
    }

    private StreamEvent parseEmbeddedAskUser(JSONObject toolUseBlock, String rawJson) {
        String id = toolUseBlock.optString("id", UUID.randomUUID().toString());
        JSONObject input = toolUseBlock.optJSONObject("input");
        if (input == null) return StreamEvent.prompt(id, "Question from LLM", "ask_user", new ArrayList<>(), rawJson);
        return parseAskUserQuestion(id, input, rawJson);
    }

    private StreamEvent parseAskUserQuestion(String id, JSONObject input, String rawJson) {
        JSONArray questionsArray = input.optJSONArray("questions");
        if (questionsArray != null && questionsArray.length() > 0) {
            JSONObject firstQ = questionsArray.optJSONObject(0);
            if (firstQ != null) return parseSingleQuestion(id, firstQ, rawJson);
        }
        return parseSingleQuestion(id, input, rawJson);
    }

    private StreamEvent parseSingleQuestion(String id, JSONObject qObj, String rawJson) {
        String question = qObj.optString("question", qObj.optString("message", "Question from LLM"));
        List<String> options = new ArrayList<>();
        JSONArray optionsArray = qObj.optJSONArray("options");
        if (optionsArray != null) {
            for (int i = 0; i < optionsArray.length(); i++) {
                Object opt = optionsArray.opt(i);
                if (opt instanceof JSONObject optObj) options.add(optObj.optString("label", optObj.toString()));
                else options.add(String.valueOf(opt));
            }
        }
        return StreamEvent.prompt(id, question, "ask_user", options, rawJson);
    }
}
