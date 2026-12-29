package com.scivicslab.chatui.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scivicslab.chatui.core.rest.TokenUsage;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The notifications of {@code codex app-server} become the events Claude Code's lines do. The samples under
 * {@code codex/} were recorded from {@code codex-cli 0.171.0} on 2026-12-29 ({@code CodexOnAppServer_261229_oo01}).
 */
class CodexEventParserTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final CodexEventParser parser = new CodexEventParser();

    private List<StreamEvent> parse(String method, String singleQuotedParams) throws Exception {
        return parser.parse(MAPPER.readTree("{\"method\":\"" + method + "\",\"params\":" + singleQuotedParams.replace('\'', '"') + "}"));
    }

    /** The events of each turn of a recorded sample, each turn read by a parser of its own. */
    private static List<List<StreamEvent>> recorded(String sample) throws Exception {
        Map<String, CodexEventParser> parsers = new LinkedHashMap<>();
        Map<String, List<StreamEvent>> turns = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Path.of(CodexEventParserTest.class.getResource("/codex/" + sample + ".jsonl").toURI()))) {
            JsonNode notification = MAPPER.readTree(line);
            JsonNode params = notification.path("params");
            String turn = params.path("turnId").asText(params.path("turn").path("id").asText());
            turns.computeIfAbsent(turn, t -> new ArrayList<>())
                    .addAll(parsers.computeIfAbsent(turn, t -> new CodexEventParser()).parse(notification));
        }
        return List.copyOf(turns.values());
    }

    private static List<StreamEvent> ofType(List<StreamEvent> events, String type) {
        return events.stream().filter(e -> type.equals(e.type())).toList();
    }

    @Test
    void aRecordedAnswerArrivesInPiecesOnce() throws Exception {
        List<StreamEvent> turn = recorded("stream").get(0);
        List<StreamEvent> pieces = ofType(turn, "assistant");
        assertTrue(pieces.size() > 10, "pieces: " + pieces.size());
        String text = String.join("", pieces.stream().map(StreamEvent::content).toList());
        assertTrue(text.startsWith("KUMQUAT.\n\nRivers flow"), text);
        assertEquals(text.indexOf("KUMQUAT"), text.lastIndexOf("KUMQUAT"), "the completed message adds nothing already sent");
        StreamEvent usage = ofType(turn, CodexEventParser.USAGE).getFirst();
        assertEquals(258_400, usage.modelUsage().contextWindow());
        assertTrue(usage.usage().total() > 10_000, usage.usage().toString());
        assertEquals("result", turn.getLast().type());
    }

    @Test
    void aRecordedShellCommandIsAToolCallWithItsOutput() throws Exception {
        List<StreamEvent> turn = recorded("stream").get(1);
        StreamEvent use = ofType(turn, "tool_use").getFirst();
        StreamEvent result = ofType(turn, "tool_result").getFirst();
        assertEquals("command_execution", use.toolName());
        assertTrue(use.content().contains("echo hi"), use.content());
        assertEquals(use.toolUseId(), result.toolUseId());
        assertFalse(result.isError());
        assertTrue(result.content().startsWith("HT"), result.content());
        assertEquals(2, ofType(turn, CodexEventParser.USAGE).size(), "one for each request to the model");
    }

    @Test
    void recordedInterruptionCompactionAndFailureEndTheirTurns() throws Exception {
        for (String sample : List.of("interrupt", "compact", "errors")) {
            for (List<StreamEvent> turn : recorded(sample)) {
                if (turn.size() == 1 && CodexEventParser.USAGE.equals(turn.getFirst().type())) continue; // told again by a resume
                assertEquals("result", turn.getLast().type(), sample + ": " + turn);
            }
        }
        assertTrue(recorded("interrupt").stream().flatMap(List::stream).anyMatch(e -> "error".equals(e.type()) && e.content().contains("interrupted")));
        assertTrue(recorded("errors").stream().flatMap(List::stream).anyMatch(e -> CodexEventParser.MODEL_NOT_FOUND.equals(e.subtype())));
    }

    @Test
    void aCommandWithNonZeroExitIsAnErrorResult() throws Exception {
        List<StreamEvent> done = parse("item/completed", "{'item':{'id':'i2','type':'commandExecution','command':'false',"
                + "'aggregatedOutput':null,'exitCode':1,'status':'failed'}}");
        assertTrue(done.getFirst().isError());
        assertEquals("\n(exit code 1)", done.getFirst().content());
    }

    @Test
    void aMessageAddsOnlyWhatItsDeltasDidNotSay_andAnotherBeginsAParagraph() throws Exception {
        assertEquals("po", parse("item/agentMessage/delta", "{'itemId':'a','delta':'po'}").getFirst().content());
        assertEquals("ng", parse("item/completed", "{'item':{'id':'a','type':'agentMessage','text':'pong'}}").getFirst().content());
        assertEquals("\n\nnext", parse("item/completed", "{'item':{'id':'b','type':'agentMessage','text':'next'}}").getFirst().content());
    }

    @Test
    void theInputIsSplitIntoReadWrittenAndNew() throws Exception {
        StreamEvent usage = parse("thread/tokenUsage/updated", "{'tokenUsage':{'last':{'inputTokens':100,'cachedInputTokens':60,"
                + "'cacheWriteInputTokens':30,'outputTokens':5},'modelContextWindow':1000}}").getFirst();
        assertEquals(new TokenUsage(10, 30, 60, 5), usage.usage());
    }

    @Test
    void anErrorCodexRetriesIsNotAFailure() throws Exception {
        assertEquals("thinking", parse("error", "{'willRetry':true,'error':{'message':'Reconnecting... 1/5'}}").getFirst().type());
        StreamEvent failed = parse("error", "{'willRetry':false,'error':{'message':'stream failed','additionalDetails':'timeout'}}").getFirst();
        assertEquals("error", failed.type());
        assertEquals("stream failed (timeout)", failed.content());
        assertEquals("error", parse("error", "{'error':{'message':'m','codexErrorInfo':{'httpConnectionFailed':{'httpStatusCode':500}}}}").getFirst().type());
    }

    @Test
    void aWebSearchIsReportedWhenItIsComplete() throws Exception {
        assertTrue(parse("item/started", "{'item':{'id':'w','type':'webSearch','query':''}}").isEmpty());
        List<StreamEvent> done = parse("item/completed", "{'item':{'id':'w','type':'webSearch','query':'東京 満潮','action':{'type':'search'}}}");
        assertEquals(List.of("tool_use", "tool_result"), done.stream().map(StreamEvent::type).toList());
        assertEquals("web_search", done.getFirst().toolName());
        assertEquals("{\"query\":\"東京 満潮\"}", done.getFirst().content());
        assertEquals("w", done.getLast().toolUseId());
    }

    @Test
    void anMcpCallIsNamedByItsServerAndItsResultIsItsText() throws Exception {
        String item = "'id':'m','type':'mcpToolCall','server':'docs','tool':'find','arguments':{'q':1}";
        assertEquals("docs/find", parse("item/started", "{'item':{" + item + "}}").getFirst().toolName());
        assertEquals("a\nb", parse("item/completed", "{'item':{" + item + ",'status':'completed','error':null,"
                + "'result':{'content':[{'type':'text','text':'a'},{'type':'text','text':'b'}]}}}").getFirst().content());
        StreamEvent failed = parse("item/completed", "{'item':{" + item + ",'status':'failed','result':null,'error':{'message':'no'}}}").getFirst();
        assertTrue(failed.isError());
        assertEquals("no", failed.content());
    }

    @Test
    void whatIsNotOfTheConversationIsNoEvent() throws Exception {
        assertTrue(parse("turn/started", "{'turn':{'id':'t'}}").isEmpty());
        assertTrue(parse("account/rateLimits/updated", "{}").isEmpty());
        assertTrue(parse("item/completed", "{'item':{'id':'u','type':'userMessage','content':[]}}").isEmpty());
    }
}
