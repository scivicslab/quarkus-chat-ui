package com.scivicslab.chatui.harness;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure unit test for {@code CliHarnessProvider_260912_oo01}: the whole of a tool_use block's input
 * and of a tool_result block's content survive parsing, and a line holding text and a tool call
 * yields both.
 */
class StreamEventParserTest {

    private final StreamEventParser parser = new StreamEventParser();

    @Test
    void parse_assistantLineWithTextAndToolUse_yieldsTextThenToolUseWithWholeInput() {
        String line = """
                {"type":"assistant","message":{"role":"assistant","content":[
                  {"type":"text","text":"Let me look."},
                  {"type":"tool_use","id":"toolu_01","name":"Read","input":{"file_path":"/tmp/a.txt","limit":5}}
                ]},"session_id":"s1"}""".replace("\n", "");
        List<StreamEvent> events = parser.parse(line);
        assertEquals(2, events.size(), events.toString());
        assertEquals("assistant", events.get(0).type());
        assertEquals("Let me look.", events.get(0).content());
        assertEquals("tool_use", events.get(1).type());
        assertEquals("Read", events.get(1).toolName());
        assertEquals("toolu_01", events.get(1).toolUseId());
        assertTrue(events.get(1).content().contains("\"file_path\":\"/tmp/a.txt\""), events.get(1).content());
        assertTrue(events.get(1).content().contains("\"limit\":5"), events.get(1).content());
    }

    @Test
    void parse_userLineWithStringToolResult_yieldsToolResultPairedById() {
        String line = """
                {"type":"user","message":{"role":"user","content":[
                  {"type":"tool_result","tool_use_id":"toolu_01","content":"hello from a.txt"}
                ]}}""".replace("\n", "");
        List<StreamEvent> events = parser.parse(line);
        assertEquals(1, events.size());
        assertEquals("tool_result", events.get(0).type());
        assertEquals("toolu_01", events.get(0).toolUseId());
        assertEquals("hello from a.txt", events.get(0).content());
        assertFalse(events.get(0).isError());
    }

    @Test
    void parse_userLineWithArrayToolResultAndError_joinsTextBlocksAndKeepsErrorFlag() {
        String line = """
                {"type":"user","message":{"role":"user","content":[
                  {"type":"tool_result","tool_use_id":"toolu_02","is_error":true,
                   "content":[{"type":"text","text":"line one"},{"type":"text","text":"line two"}]}
                ]}}""".replace("\n", "");
        List<StreamEvent> events = parser.parse(line);
        assertEquals(1, events.size());
        assertEquals("line one\nline two", events.get(0).content());
        assertTrue(events.get(0).isError());
    }

    @Test
    void parse_userLineWithCompactSummary_isDropped() {
        String line = """
                {"type":"user","message":{"role":"user","content":"This session is being continued from a previous conversation that ran out of context. The summary below covers the earlier portion."},"session_id":"s1"}""";
        assertTrue(parser.parse(line).isEmpty(), "the summary a /compact continues from is the CLI's own business");
    }

    @Test
    void parse_userLineWithLocalCommandStdout_isShownAsText() {
        String line = """
                {"type":"user","message":{"role":"user","content":"<local-command-stdout>Compacted </local-command-stdout>"},"session_id":"s1"}""";
        List<StreamEvent> events = parser.parse(line);
        assertEquals(1, events.size(), events.toString());
        assertEquals("local_command_output", events.get(0).type());
        assertEquals("Compacted", events.get(0).content());
    }

    @Test
    void parse_userLineWithEmptyLocalCommandStdout_yieldsNothing() {
        String line = """
                {"type":"user","message":{"role":"user","content":"<local-command-stdout></local-command-stdout>"}}""";
        assertTrue(parser.parse(line).isEmpty());
    }

    @Test
    void parse_resultLine_carriesSessionIdAndFinalText() {
        String line = "{\"type\":\"result\",\"subtype\":\"success\",\"session_id\":\"s1\","
                + "\"result\":\"done\",\"total_cost_usd\":0.01,\"duration_ms\":1200}";
        List<StreamEvent> events = parser.parse(line);
        assertEquals(1, events.size());
        assertEquals("result", events.get(0).type());
        assertEquals("s1", events.get(0).sessionId());
        assertEquals("done", events.get(0).content());
    }

    @Test
    void parse_failedResultWithErrorsArray_carriesTheMessage() {
        // What the CLI printed when --resume named a session it had already deleted.
        String line = "{\"type\":\"result\",\"subtype\":\"error_during_execution\",\"is_error\":true,"
                + "\"session_id\":\"s1\",\"errors\":[\"No conversation found with session ID: s1\"]}";
        List<StreamEvent> events = parser.parse(line);
        assertEquals(2, events.size(), "the message, then the end of the turn");
        assertEquals("error", events.get(0).type());
        assertEquals("No conversation found with session ID: s1", events.get(0).content());
        assertEquals("result", events.get(1).type());
        assertTrue(events.get(1).isError());
    }

    @Test
    void parse_failedResultWithNeitherField_namesTheSubtype() {
        String line = "{\"type\":\"result\",\"subtype\":\"error_max_turns\",\"is_error\":true}";
        assertEquals("Unknown error (error_max_turns)", parser.parse(line).get(0).content());
    }

    @Test
    void parse_blankOrInvalidLine_yieldsNothingOrError() {
        assertTrue(parser.parse("   ").isEmpty());
        assertNull(parser.parse("not json").get(0).sessionId());
        assertEquals("error", parser.parse("not json").get(0).type());
    }
    // The retry line is modelled on the CLI's own session record (a meta line naming the withdrawn messages in
    // retractedMessageUuids, with the retry notice as its text); the raw stream line itself could not be
    // provoked (CliHarnessProvider_260912_oo01).
    @Test
    void parse_retryNoticeNamingWithdrawnMessages_yieldsARetractionNotAToolResult() {
        String line = """
                {"type":"user","isMeta":true,"turnCompanion":true,"retractedMessageUuids":["u-a0","u-a"],
                 "message":{"role":"user","content":[{"type":"text","text":"The previous response failed to produce a valid tool call. Please retry the tool call now."}]},
                 "session_id":"s1"}""".replace("\n", "");
        List<StreamEvent> events = parser.parse(line);
        assertEquals(1, events.size(), events.toString());
        assertEquals("retraction", events.get(0).type());
        assertEquals("u-a0,u-a", events.get(0).content());
    }

    @Test
    void parse_retryNoticeWithoutNames_isStillARetraction() {
        String asBlocks = """
                {"type":"user","message":{"role":"user","content":[{"type":"text","text":"The previous response failed to produce a valid tool call. Please retry the tool call now."}]}}""";
        String asString = """
                {"type":"user","message":{"role":"user","content":"The previous response failed to produce a valid tool call. Please retry the tool call now."}}""";
        for (String line : List.of(asBlocks, asString)) {
            List<StreamEvent> events = parser.parse(line);
            assertEquals(1, events.size(), line);
            assertEquals("retraction", events.get(0).type(), line);
            assertNull(events.get(0).content(), line);
        }
    }

    @Test
    void parse_otherUserTextLines_areNotRetractions() {
        String line = """
                {"type":"user","message":{"role":"user","content":[{"type":"text","text":"A reminder from the system."}]}}""";
        for (StreamEvent e : parser.parse(line)) assertFalse("retraction".equals(e.type()), e.toString());
    }

    // ---- Pieces (--include-partial-messages). The lines are modelled on Claude Code 2.1.358. ----

    private static String piece(String event) {
        return "{\"type\":\"stream_event\",\"event\":" + event + ",\"parent_tool_use_id\":null,\"session_id\":\"s1\"}";
    }

    private static String start(String id) {
        return piece("{\"type\":\"message_start\",\"message\":{\"id\":\"" + id + "\",\"content\":[]}}");
    }

    private static String open(int index, String kind) {
        return piece("{\"type\":\"content_block_start\",\"index\":" + index + ",\"content_block\":{\"type\":\"" + kind
                + "\",\"" + kind + "\":\"\"}}");
    }

    private static String more(int index, String kind, String text) {
        return piece("{\"type\":\"content_block_delta\",\"index\":" + index + ",\"delta\":{\"type\":\"" + kind
                + "_delta\",\"" + kind + "\":\"" + text + "\"}}");
    }

    private static String whole(String id, String kind, String text) {
        return "{\"type\":\"assistant\",\"message\":{\"id\":\"" + id + "\",\"role\":\"assistant\",\"content\":[{\"type\":\""
                + kind + "\",\"" + kind + "\":\"" + text + "\"}],\"usage\":{\"input_tokens\":7,\"output_tokens\":3}},"
                + "\"parent_tool_use_id\":null,\"session_id\":\"s1\"}";
    }

    private static String abandoned(String id, int from) {
        return "{\"type\":\"stream_event\",\"event\":{\"type\":\"message_stop\"},\"abandoned_blocks\":{\"api_message_id\":\""
                + id + "\",\"from_block_index\":" + from + "},\"parent_tool_use_id\":null,\"session_id\":\"s1\"}";
    }

    /** The events with content, each as {@code type:content}. */
    private List<String> read(String... lines) {
        List<String> read = new java.util.ArrayList<>();
        for (String line : lines) {
            for (StreamEvent e : parser.parse(line)) {
                if (e.content() != null && !e.content().isEmpty()) read.add(e.type() + ":" + e.content());
            }
        }
        return read;
    }

    @Test
    void pieces_areTheEventsAndTheWholeBlockAddsNothing() {
        assertEquals(List.of("thinking:Let me ", "thinking:see.", "assistant:The ", "assistant:answer."),
                read(start("m1"), open(0, "thinking"), more(0, "thinking", "Let me "), more(0, "thinking", "see."),
                        whole("m1", "thinking", "Let me see."), open(1, "text"), more(1, "text", "The "),
                        more(1, "text", "answer."), whole("m1", "text", "The answer.")));
    }

    @Test
    void theWholeBlockGivesWhatNoPieceCarried() {
        assertEquals(List.of("assistant:The ", "assistant:answer."),
                read(start("m1"), open(0, "text"), more(0, "text", "The "), whole("m1", "text", "The answer.")));
        assertEquals(List.of("thinking:Never streamed"),
                read(start("m2"), open(0, "thinking"), whole("m2", "thinking", "Never streamed")));
        assertEquals(List.of("assistant:Not streamed at all"), read(whole("m3", "text", "Not streamed at all")));
    }

    @Test
    void theWholeBlockStillCarriesTheUsage() {
        read(start("m1"), open(0, "text"), more(0, "text", "All."));
        List<StreamEvent> events = parser.parse(whole("m1", "text", "All."));
        assertEquals(1, events.stream().filter(e -> e.usage() != null).count(), events.toString());
    }

    @Test
    void theSameTextInTwoMessagesIsPassedOnTwice() {
        String[] once = {open(0, "text"), more(0, "text", "Again.")};
        assertEquals(List.of("assistant:Again.", "assistant:Again."),
                read(start("m1"), once[0], once[1], whole("m1", "text", "Again."),
                        start("m2"), once[0], once[1], whole("m2", "text", "Again.")));
    }

    @Test
    void anAbandonedMessagesTextIsWithdrawn() {
        assertEquals(List.of("assistant:Half an ", "assistant:ans", "text_withdrawn:Half an ans", "assistant:Whole."),
                read(start("m1"), open(0, "text"), more(0, "text", "Half an "), more(0, "text", "ans"), abandoned("m1", 0),
                        start("m2"), open(0, "text"), more(0, "text", "Whole."), whole("m2", "text", "Whole.")));
    }

    @Test
    void aCompleteBlockBeforeTheAbandonedOneStays() {
        assertEquals(List.of("assistant:Complete. ", "assistant:Hal", "text_withdrawn:Hal"),
                read(start("m1"), open(0, "text"), more(0, "text", "Complete. "), whole("m1", "text", "Complete. "),
                        open(1, "text"), more(1, "text", "Hal"), abandoned("m1", 1), start("m2")));
    }

    @Test
    void anUnfinishedMessageReplacedByAWholeOneIsWithdrawnFirst() {
        assertEquals(List.of("assistant:Hal", "text_withdrawn:Hal", "assistant:Whole."),
                read(start("m1"), open(0, "text"), more(0, "text", "Hal"), whole("m2", "text", "Whole.")));
    }

    @Test
    void aTurnThatEndsMidMessageWithdrawsNothingFromTheNext() {
        assertEquals(List.of("assistant:Hal", "assistant:Next."),
                read(start("m1"), open(0, "text"), more(0, "text", "Hal"),
                        "{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"s1\"}",
                        start("m2"), open(0, "text"), more(0, "text", "Next.")).stream()
                        .filter(e -> !e.startsWith("system:")).toList());
    }

    @Test
    void aSubagentsPiecesAreNotUsedAndItsWholeTextIs() {
        String of = "\"parent_tool_use_id\":\"toolu_9\"";
        String none = "\"parent_tool_use_id\":null";
        assertEquals(List.of("assistant:Mine", "assistant:Theirs", "assistant: too"),
                read(start("m1"), open(0, "text"), more(0, "text", "Mine"),
                        start("x1").replace(none, of), open(0, "text").replace(none, of),
                        more(0, "text", "Theirs").replace(none, of), whole("x1", "text", "Theirs").replace(none, of),
                        more(0, "text", " too"), whole("m1", "text", "Mine too")));
    }

    @Test
    void parse_retractionAsTheCliStreamsIt_namesTheMessages() {
        List<StreamEvent> events = parser.parse("""
                {"type":"user","isSynthetic":true,"retracted_message_uuids":["u-1"],"message":{"role":"user","content":[{"type":"text","text":"The previous response failed to produce a valid tool call. Please retry the tool call now."}]}}""");
        assertEquals("retraction", events.get(0).type());
        assertEquals("u-1", events.get(0).content());
    }

    /** The line Claude Code 2.1.358 streams when a hook of {@code event} sends the model back to work. */
    private static String hookFeedback(String field, String event) {
        return "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":"
                + "\"" + event + " hook feedback:\\nWrite the same reply once more, in full.\"}]},\"parent_tool_use_id\":null,"
                + "\"session_id\":\"s1\",\"isSynthetic\":true,\"" + field + "\":{\"event\":\"" + event + "\",\"text_at\":20}}";
    }

    @Test
    void parse_feedbackOfAStopHook_withdrawsTheResponseItRefused() {
        for (String field : List.of("hook_feedback", "hookFeedback")) {
            List<StreamEvent> events = parser.parse(hookFeedback(field, "Stop"));
            assertEquals(1, events.size(), events.toString());
            assertEquals("retraction", events.get(0).type(), field);
            assertNull(events.get(0).content(), field);
        }
    }

    @Test
    void parse_feedbackOfAnotherHookOrOfASubagent_isNotARetraction() {
        String ofSubagent = hookFeedback("hook_feedback", "Stop")
                .replace("\"parent_tool_use_id\":null", "\"parent_tool_use_id\":\"toolu_1\"");
        for (String line : List.of(hookFeedback("hook_feedback", "PostToolUse"), ofSubagent)) {
            for (StreamEvent e : parser.parse(line)) assertFalse("retraction".equals(e.type()), e.toString());
        }
    }
}
