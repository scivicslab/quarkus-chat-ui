package com.scivicslab.chatui.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.scivicslab.chatui.core.rest.ChatEvent;

/**
 * What the conversation is sent when the CLI withdraws a response and asks the model to answer again: the
 * withdrawn text, then a retraction, then the retry's text. The lines are modelled on the CLI's own session
 * record (the withdrawn response was streamed as an ordinary assistant line before the retry notice).
 */
class ClaudeCodeRetractionTest {

    private static final String WITHDRAWN = """
            {"type":"assistant","message":{"id":"msg_A","role":"assistant","content":[{"type":"text","text":"<invoke name=\\"create_chat\\">\\n<parameter name=\\"reason\\">first draft</parameter>\\n</invoke>"}]},"uuid":"u-a","session_id":"s1"}""";
    private static final String NOTICE = """
            {"type":"user","isMeta":true,"turnCompanion":true,"retractedMessageUuids":["u-a0","u-a"],"message":{"role":"user","content":[{"type":"text","text":"The previous response failed to produce a valid tool call. Please retry the tool call now."}]},"session_id":"s1"}""";
    private static final String RETRY = """
            {"type":"assistant","message":{"id":"msg_B","role":"assistant","content":[{"type":"text","text":"Retrying.\\n\\n<invoke name=\\"create_chat\\">\\n<parameter name=\\"reason\\">second draft</parameter>\\n</invoke>"}]},"uuid":"u-b","session_id":"s1"}""";

    @Test
    void aRetractionLineBetweenTwoResponsesReachesTheConversationAsARetraction() throws Exception {
        Path dir = Files.createTempDirectory("provider-retraction-test");
        ClaudeCodeProvider provider = new ClaudeCodeProvider(
                new HarnessSettings("default", dir, 1, "sonnet", null, dir), "p", "c", dir,
                com.scivicslab.chatui.agent.ToolSet.FULL);
        StreamEventParser parser = new StreamEventParser();
        List<ChatEvent> sent = new ArrayList<>();
        for (String line : List.of(WITHDRAWN, NOTICE, RETRY)) {
            for (StreamEvent e : parser.parse(line)) provider.dispatch(e, sent::add, new boolean[1], new boolean[1]);
        }

        assertEquals(List.of("delta", "retraction", "delta"), sent.stream().map(ChatEvent::type).toList(), sent.toString());
        assertEquals("u-a0,u-a", sent.get(1).content());
    }

    /** The lines are those of Claude Code 2.1.358 with a Stop hook that refuses the first answer. */
    @Test
    void anAnswerRefusedByAStopHookIsWithdrawnBeforeTheRewrittenOne() throws Exception {
        String refused = """
                {"type":"assistant","message":{"id":"msg_A","role":"assistant","content":[{"type":"text","text":"Shall I go on?"}]},"uuid":"u-a","session_id":"s1"}""";
        String feedback = """
                {"type":"user","message":{"role":"user","content":[{"type":"text","text":"Stop hook feedback:\\nWrite the same reply once more, in full."}]},"parent_tool_use_id":null,"session_id":"s1","uuid":"u-f","isSynthetic":true,"hook_feedback":{"event":"Stop","text_at":20}}""";
        String rewritten = """
                {"type":"assistant","message":{"id":"msg_B","role":"assistant","content":[{"type":"text","text":"Shall I go on? (rewritten)"}]},"uuid":"u-b","session_id":"s1"}""";
        Path dir = Files.createTempDirectory("provider-stop-hook-test");
        ClaudeCodeProvider provider = new ClaudeCodeProvider(
                new HarnessSettings("default", dir, 1, "sonnet", null, dir), "p", "c", dir,
                com.scivicslab.chatui.agent.ToolSet.FULL);
        StreamEventParser parser = new StreamEventParser();
        List<ChatEvent> sent = new ArrayList<>();
        for (String line : List.of(refused, feedback, rewritten)) {
            for (StreamEvent e : parser.parse(line)) provider.dispatch(e, sent::add, new boolean[1], new boolean[1]);
        }

        assertEquals(List.of("delta", "retraction", "delta"), sent.stream().map(ChatEvent::type).toList(), sent.toString());
        assertEquals("Shall I go on? (rewritten)", sent.get(2).content());
    }

    @Test
    void textWithdrawnByTheParserReachesTheConversationWithItsText() throws Exception {
        Path dir = Files.createTempDirectory("provider-withdrawn-test");
        ClaudeCodeProvider provider = new ClaudeCodeProvider(
                new HarnessSettings("default", dir, 1, "sonnet", null, dir), "p", "c", dir,
                com.scivicslab.chatui.agent.ToolSet.FULL);
        List<ChatEvent> sent = new ArrayList<>();
        provider.dispatch(StreamEvent.text(StreamEvent.TEXT_WITHDRAWN, "Hal"), sent::add, new boolean[1], new boolean[1]);

        assertEquals("text_withdrawn", sent.get(0).type());
        assertEquals("Hal", sent.get(0).content());
    }
}
