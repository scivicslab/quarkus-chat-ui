import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An OpenAI-compatible server that answers from a script, for the browser checks of the console. No real model is
 * involved, so a check gets the same turns every time. Run it outside the Maven build, then start the throwaway
 * instance with {@code -Dchat-ui.servers=http://127.0.0.1:<port> -Dchat-ui.default-model=fake}.
 *
 * <pre>
 * java -cp ~/works/w206-e2e-test/target/w206-e2e-test-1.0.0-shaded.jar e2e/ScriptedModelServer.java 28978
 * </pre>
 *
 * The script reads the last message of each call:
 * <ul>
 * <li>{@code SCENARIO-R}: ask chat-03 with {@code ask_chat}; chat-03 answers {@code REPLY-ME} with "R42"; the reply
 * starts a turn that calls {@code accept_reply} and then writes a final answer to the person, {@code FINAL-FOR-PERSON}
 * (ViewToggleCheck).</li>
 * <li>{@code SCENARIO-A}: send two requests to chat-02 (one urgent) and register a promised report on chat-03;
 * {@code TASK-WORK} holds chat-02's turn open (TimekeeperViewCheck).</li>
 * <li>{@code SCENARIO-G}: set superiors and role edges among chat-02..05 (one role target in project2);
 * {@code SCENARIO-G2}: move chat-05 under chat-01, give chat-02's "worker" to chat-05, and make chat-05 chat-04's
 * "tester" and chat-01's "archivist" (a role with no emoji of its own), so chat-05 plays four roles;
 * {@code SCENARIO-G3}: make project2/chat-01 chat-02's "translator", a role edge into another project;
 * {@code SCENARIO-G4}: make chat-01 on node b chat-03's "reviewer", a role on another chat-ui instance (ConversationGraphCheck).</li>
 * <li>{@code SCENARIO-T}: call {@code list_running_tools} and {@code search_docs}, which reach the AI-workspace and
 * html-saurus as nodes; the turn ends with {@code TOOLS-DONE} followed by their results (ToolNodesCheck).</li>
 * <li>{@code SCENARIO-X1}: the first reply is GLM-5.3's call markup left in the text, the one after the note "Your tool
 * call was not understood" is a real {@code write}, and the turn ends with {@code X1-DONE}; {@code SCENARIO-X2}: every reply
 * is the markup (ToolCallingCheck).</li>
 * <li>The end-of-turn reminder check registers a reminder only for an answer that says "I will report back".</li>
 * <li>{@code SCENARIO-M}: {@code write} a file, {@code read} it back, and end with {@code NATIVE-DONE} followed by
 * what was read (McpServerCheck, OpenAiCompatStandardToolCalling_261120_oo01).</li>
 * <li>A revision request from html-saurus's Revise panel ({@code Review lines ...}): one proposal in the JSON form the
 * panel reads, quoting the first twelve characters of the text (RevisionPanel_261120_oo01).</li>
 * <li>The redraw loop of a Workflow: a request to write a drawing prompt gets a new prompt each time; a request to judge
 * an image is answered with a fault the first time, and when it holds {@code NEVER-OK}, and with {@code OK} otherwise. The
 * image that came with it is kept in {@code judged-<n>.txt} of the directory given as the second argument
 * (ImageReviewLoopCheck, ImageReviewLoop_261223_oo01).</li>
 * <li>{@code IMG-SHOW}: an answer that refers to nine pictures and carries raw html with event handlers by path and address (LocalImageCheck).</li>
 * <li>{@code WIDE-SHOW}: an answer with a wide table, a long code line, a long address and a quotation (ResponsiveCheck).</li>
 * <li>A prediction request from the Suggest prompt button: six prompts {@code PREDICT-ONE} to {@code PREDICT-SIX} in a
 * fenced JSON array, or a sentence that is no list when the conversation holds {@code PREDICT-BAD} (SuggestPromptCheck).</li>
 * <li>A work frame update request from the keeper (\"You keep a work frame ...\"): a patch with two open topics, the first with two steps.</li>
 * <li>{@code SCENARIO-N}: {@code read} three files one after another, then wait 30 seconds before the answer
 * {@code N-DONE}, so the turn is still running when the check asks for an explanation. An explanation request from the
 * Narrate turn view ("Below is the record of an AI agent's current turn") is answered with {@code NARRATION-OK} and
 * what its record holds: the tools named, the model step and tool call counts, whether the turn had ended, and the
 * language the answer is asked in as {@code lang=} (TurnNarrationCheck, TurnNarration_261221_oo01,
 * NarrationLanguage_261221_oo01).</li>
 * <li>Anything else: "OK. I will report back in 12 minutes."</li>
 * </ul>
 * When the request carries {@code tools}, as the openai-compat provider sends them, a scripted call is sent as
 * {@code tool_calls} rather than as {@code <invoke>} text, and tool results that end the request are read as
 * {@code Tool result (<name>):} text, so every scenario runs either way.
 * <ul>
 * </ul>
 */
public class ScriptedModelServer {

    /** The {@code read} calls SCENARIO-N has made in its current turn. */
    static final java.util.concurrent.atomic.AtomicInteger narrationReads = new java.util.concurrent.atomic.AtomicInteger();

    static final Pattern NARRATION_COUNTS = Pattern.compile("So far it has made (\\d+) model steps and (\\d+) tool calls");
    static final Pattern NARRATION_TOOL = Pattern.compile(", tool (\\S+):");
    static final Pattern NARRATION_LANGUAGE = Pattern.compile("Answer the person in ([^.]+)\\.");

    /** Set once the first update of a conversation holding REREAD-ONCE has been answered with {}. */
    static volatile boolean rereadAnswered;

    static final ObjectMapper JSON = new ObjectMapper();

    static final String WIDE_ANSWER = """
            ## Wide content

            WIDE-DONE with `inline code` and a [link](https://example.org/a/very/long/path/that/does/not/break/anywhere/in/the/middle/of/a/phone/screen).

            | Name | Host | Path | State | Started | Owner | Remarks |
            |---|---|---|---|---|---|---|
            | first-long-name | host-0001.example.org | /var/lib/service/first/data | running | 2026-12-27T10:00:00 | operator | nothing to add |
            | second-long-name | host-0002.example.org | /var/lib/service/second/data | stopped | 2026-12-27T11:00:00 | operator | nothing to add |

            ```java
            public static final String A_LONG_LINE = "0123456789012345678901234567890123456789012345678901234567890123456789012345678901234567890123456789";
            ```

            > A quotation, and https://example.org/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
            """;

    static final String CALLS_A = """
            <function_calls>
            <invoke name="ask_chat">
            <parameter name="chatId">02</parameter>
            <parameter name="prompt">TASK-WORK please read the long list</parameter>
            <reason>start the long job</reason>
            </invoke>
            <invoke name="ask_chat_urgent">
            <parameter name="chatId">02</parameter>
            <parameter name="prompt">STATUS how far have you got?</parameter>
            <reason>ask for a status report</reason>
            </invoke>
            <invoke name="expect_report">
            <parameter name="chatId">03</parameter>
            <parameter name="requestId">project1/chat-01:s9:t9:r9</parameter>
            <parameter name="minutes">30</parameter>
            <reason>chat-03 promised a report</reason>
            </invoke>
            </function_calls>""";

    static final String GRAPH_G = """
            <function_calls>
            <invoke name="set_superior">
            <parameter name="chatId">03</parameter>
            <parameter name="superiorChatId">02</parameter>
            <reason>build the graph</reason>
            </invoke>
            <invoke name="set_superior">
            <parameter name="chatId">04</parameter>
            <parameter name="superiorChatId">02</parameter>
            <reason>build the graph</reason>
            </invoke>
            <invoke name="set_superior">
            <parameter name="chatId">05</parameter>
            <parameter name="superiorChatId">03</parameter>
            <reason>build the graph</reason>
            </invoke>
            <invoke name="set_collaborator">
            <parameter name="chatId">02</parameter>
            <parameter name="role">worker</parameter>
            <parameter name="collaboratorChatId">03</parameter>
            <reason>build the graph</reason>
            </invoke>
            <invoke name="set_collaborator">
            <parameter name="chatId">02</parameter>
            <parameter name="role">reviewer</parameter>
            <parameter name="collaboratorChatId">04</parameter>
            <reason>build the graph</reason>
            </invoke>
            <invoke name="set_collaborator">
            <parameter name="chatId">03</parameter>
            <parameter name="role">helper</parameter>
            <parameter name="collaboratorChatId">05</parameter>
            <reason>build the graph</reason>
            </invoke>
            <invoke name="set_collaborator">
            <parameter name="chatId">05</parameter>
            <parameter name="role">auditor</parameter>
            <parameter name="collaboratorChatId">project2/05</parameter>
            <reason>build the graph</reason>
            </invoke>
            </function_calls>""";

    static final String GRAPH_G2 = """
            <function_calls>
            <invoke name="set_superior">
            <parameter name="chatId">05</parameter>
            <parameter name="superiorChatId">01</parameter>
            <reason>build the graph</reason>
            </invoke>
            <invoke name="set_collaborator">
            <parameter name="chatId">02</parameter>
            <parameter name="role">worker</parameter>
            <parameter name="collaboratorChatId">05</parameter>
            <reason>build the graph</reason>
            </invoke>
            <invoke name="set_collaborator">
            <parameter name="chatId">04</parameter>
            <parameter name="role">tester</parameter>
            <parameter name="collaboratorChatId">05</parameter>
            <reason>build the graph</reason>
            </invoke>
            <invoke name="set_collaborator">
            <parameter name="chatId">01</parameter>
            <parameter name="role">archivist</parameter>
            <parameter name="collaboratorChatId">05</parameter>
            <reason>a role name with no emoji of its own</reason>
            </invoke>
            </function_calls>""";

    static final String GRAPH_G3 = """
            <function_calls>
            <invoke name="set_collaborator">
            <parameter name="chatId">02</parameter>
            <parameter name="role">translator</parameter>
            <parameter name="collaboratorChatId">project2/01</parameter>
            <reason>a role played by a conversation of another project</reason>
            </invoke>
            </function_calls>""";

    static final String GRAPH_G4 = """
            <function_calls>
            <invoke name="set_collaborator">
            <parameter name="chatId">03</parameter>
            <parameter name="role">reviewer</parameter>
            <parameter name="collaboratorChatId">project1/chat-01</parameter>
            <parameter name="node">b</parameter>
            <reason>a role played by a conversation of another chat-ui instance</reason>
            </invoke>
            </function_calls>""";

    static final String TOOLS_T = """
            <function_calls>
            <invoke name="list_running_tools">
            <reason>see what the AI-workspace runs</reason>
            </invoke>
            <invoke name="search_docs">
            <parameter name="query">abstraction</parameter>
            <reason>search the documentation through the html-saurus node</reason>
            </invoke>
            </function_calls>""";

    static final String ASK_03 = """
            <function_calls>
            <invoke name="ask_chat">
            <parameter name="chatId">03</parameter>
            <parameter name="prompt">REPLY-ME what is the result?</parameter>
            <reason>chat-03 knows the result</reason>
            </invoke>
            </function_calls>""";

    static final String ACCEPT = """
            <function_calls>
            <invoke name="accept_reply">
            <parameter name="requestId">%s</parameter>
            <reason>the reply answers the question</reason>
            </invoke>
            </function_calls>""";

    static final String WRITE_M = """
            <function_calls>
            <invoke name="write">
            <parameter name="path">native-e2e.txt</parameter>
            <parameter name="content">NATIVE-CONTENT-42</parameter>
            </invoke>
            </function_calls>""";

    /** GLM-5.3's own call markup, as the server leaves it in the text of a reply when it did not read it as a call. */
    static final String MARKUP_X = "<tool_call>edit<arg_key>new_string</arg_key><arg_value>X-NEW</arg_value>"
            + "<arg_key>old_string</arg_key><arg_value>X-OLD</arg_value><arg_key>path</arg_key><arg_value>x-e2e.txt</arg_value></tool_call>";

    static final String WRITE_X = """
            <function_calls>
            <invoke name="write">
            <parameter name="path">x-e2e.txt</parameter>
            <parameter name="content">X-OLD</parameter>
            </invoke>
            </function_calls>""";

    static final String READ_M = """
            <function_calls>
            <invoke name="read">
            <parameter name="path">native-e2e.txt</parameter>
            </invoke>
            </function_calls>""";

    static final String READ_N = """
            <function_calls>
            <invoke name="read">
            <parameter name="path">narration-e2e-%d.txt</parameter>
            </invoke>
            </function_calls>""";

    static final Pattern INVOKE = Pattern.compile("<invoke name=\"([^\"]+)\">(.*?)</invoke>", Pattern.DOTALL);
    static final Pattern PARAMETER = Pattern.compile("<parameter name=\"([^\"]+)\">(.*?)</parameter>", Pattern.DOTALL);

    static final Pattern REPLY_ID = Pattern.compile("\\[reply to request (\\S+?),");

    /** A work frame patch with twelve open topics, the first with twelve steps: more than a short pane can show. */
    static String tallFrame() {
        StringBuilder b = new StringBuilder("{\"overview\":\"A conversation with many topics.\",\"topics\":[");
        for (int i = 1; i <= 12; i++) {
            b.append(i > 1 ? "," : "").append("{\"title\":\"TALL topic ").append(i)
                    .append("\",\"summary\":\"Topic ").append(i).append(" of twelve.\",\"work_type\":\"implement\",\"status\":\"open\"}");
        }
        b.append("],\"steps\":[");
        for (int i = 1; i <= 12; i++) {
            b.append(i > 1 ? "," : "").append("{\"topic_id\":1,\"title\":\"Step number ").append(i)
                    .append("\",\"progress\":\"not-started\"}");
        }
        return b.append("]}").toString();
    }

    /** Twelve long instructions in a fenced JSON array, each long enough to wrap over several lines. */
    static String tallInstructions() {
        StringBuilder b = new StringBuilder("```json\n[");
        for (int i = 1; i <= 12; i++) {
            b.append(i > 1 ? ", " : "").append("\"TALL-").append(i)
                    .append(" go through every changed file one by one, explain why each change was needed, name the test that covers it, ")
                    .append("and list anything that is still open, because I want to read the whole report before I decide what to merge.\"");
        }
        return b.append("]\n```").toString();
    }

    static final AtomicInteger drawPrompts = new AtomicInteger();
    static final AtomicInteger judgements = new AtomicInteger();
    static Path imageDir = Path.of("/tmp/scripted-images");

    static String text(JsonNode message) {
        JsonNode c = message.get("content");
        if (c == null || c.isNull()) return "";
        if (c.isArray()) {
            StringBuilder b = new StringBuilder();
            for (JsonNode part : c) if (part.has("text")) b.append(part.get("text").asText());
            return b.toString();
        }
        return c.asText();
    }

    /** What the script answers to a call whose last message is {@code last}; {@code whole} is every message. */
    static String answer(String last, String whole) throws Exception {
        // The Narrate turn view: say back what the record holds, so the check can see what the material was made from.
        // First, because the record quotes other requests (the end-of-turn reminder check is one of its steps).
        if (last.startsWith("Below is the record of an AI agent's current turn")) {
            Matcher counts = NARRATION_COUNTS.matcher(last);
            Matcher language = NARRATION_LANGUAGE.matcher(last);
            java.util.Set<String> tools = new java.util.TreeSet<>();
            Matcher tool = NARRATION_TOOL.matcher(last);
            while (tool.find()) tools.add(tool.group(1));
            return "NARRATION-OK tools=" + String.join(",", tools)
                    + (counts.find() ? " modelSteps=" + counts.group(1) + " toolCalls=" + counts.group(2) : " no-counts")
                    + (last.contains("has not ended") ? " running" : " ended")
                    + (language.find() ? " lang=" + language.group(1) : " no-lang");
        }
        // The redraw loop (ImageReviewLoopCheck): a new prompt each time, and a judgement that is good from the second on.
        if (last.contains("英語のプロンプトを書いてください")) {
            return "a red bicycle leaning on a stone wall, take " + drawPrompts.incrementAndGet();
        }
        if (last.contains("合格なら OK とだけ")) {
            return judgements.get() == 1 || last.contains("NEVER-OK") ? "The wall is missing. Draw a stone wall." : "OK";
        }
        // Pictures an answer refers to (LocalImageCheck): the files are made by that check under /tmp/imgcheck.
        if (last.contains("IMG-SHOW")) {
            return "A abs inside:\n\n![inside](/tmp/imgcheck/home/works/in.png)\n\nB outside:\n\n![outside](/tmp/imgcheck/outside/o.png)\n\n"
                    + "C relative:\n\n![rel](sub/rel.png)\n\nD file url:\n\n![fu](file:///tmp/imgcheck/home/works/in.png)\n\n"
                    + "E tilde:\n\n![t](~/works/in.png)\n\nF svg file:\n\n![s](/tmp/imgcheck/home/works/in.svg)\n\n"
                    + "G http:\n\n![h](http://127.0.0.1:1/x.png)\n\nH data png:\n\n![d](data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==)\n\n"
                    + "I data svg:\n\n![ds](data:image/svg+xml;base64,PHN2Zy8+)\n\nJ raw html:\n\n<img src=\"x\" onerror=\"window.__pwned=1\"> <a href=\"#\" onclick=\"window.__pwned=1\">link</a>\n\nEND-IMG";
        }
        if (last.contains("bookkeeping check")) {
            return last.contains("I will report back") ? "REGISTER 12 | \"I will report back\"" : "NONE | nothing promised";
        }
        if (last.contains("SCENARIO-N")) {
            narrationReads.set(1);
            return READ_N.formatted(1);
        }
        if (last.contains("Tool result (read)") && whole.contains("SCENARIO-N")) {
            int n = narrationReads.incrementAndGet();
            if (n <= 3) return READ_N.formatted(n);
            Thread.sleep(30_000);   // the turn stays running while the check asks for an explanation
            return "N-DONE";
        }
        if (last.contains("TASK-WORK")) {
            Thread.sleep(3_600_000);   // the long turn
            return "finished";
        }
        // Work frame update (SuggestPromptKeeper): two open topics, the first with two steps and a term, whatever the messages say.
        if (last.startsWith("You keep a work frame of a conversation")) {
            // A frame that learned nothing the first time (SuggestFrameCheck, re-read): {} once, the usual patch after that.
            if (last.contains("REREAD-ONCE") && !rereadAnswered) { rereadAnswered = true; return "{}"; }
            if (last.contains("TALL-FRAME")) return tallFrame();   // many topics and steps, taller than the pane
            if (last.contains("SLOW-ANALYZE")) Thread.sleep(8_000);   // a long update, so a check can close and reopen the dialog mid-run
            return "{\"overview\":\"Rebuilding the connector in small steps.\","
                    + "\"topics\":[{\"title\":\"Rebuild the connector\",\"summary\":\"Rework the connector.\",\"work_type\":\"implement\",\"status\":\"open\"},"
                    + "{\"title\":\"Write the design note\",\"summary\":\"Record why.\",\"work_type\":\"write\",\"status\":\"open\"}],"
                    + "\"steps\":[{\"topic_id\":1,\"title\":\"Write the plain POJO\",\"progress\":\"done\"},"
                    + "{\"topic_id\":1,\"title\":\"Wire it into the actor tree\",\"progress\":\"in-progress\"}],"
                    + "\"terms\":[{\"topic_id\":1,\"term\":\"work frame\"}]}";
        }
        // Suggest prompt (SuggestPromptCheck): stage 2 asks for follow-ups, stage 1 asks what the last message asks
        if (last.contains("different instructions the person is likely to give next")) {
            if (last.contains("PQ-BADFOLLOW")) return "Sorry, I cannot predict that.";
            if (last.contains("TALL")) return tallInstructions();   // many long instructions, taller than the pane
            boolean decided = last.contains("The person has decided: B");
            String lead = decided ? "On design B, " : "";
            return "```json\n[\"" + lead + "PREDICT-ONE run the whole test suite and show me the failures grouped by cause, because I need to see them before merging.\", "
                    + "\"" + lead + "PREDICT-TWO show the diff of every changed file and explain why each change was needed, as a short list.\", "
                    + "\"" + lead + "PREDICT-THREE write a unit test for the empty-input case and keep it under twenty lines, because the file is already long.\", "
                    + "\"" + lead + "PREDICT-FOUR commit the work on a new branch with a message that names the reason, and do not push it anywhere.\", "
                    + "\"Yes.\"]\n```";
        }
        if (last.startsWith("Below is the last message an AI assistant wrote to a person.")) {
            if (last.contains("PQ-BAD") && !last.contains("PQ-BADFOLLOW")) return "I am sorry, I cannot tell what it asks.";
            if (last.contains("PQ-CHOICES")) {
                return "{\"question\":\"Which design should be used?\",\"choices\":["
                        + "{\"id\":\"A\",\"text\":\"Keep one actor for everything\"},"
                        + "{\"id\":\"B\",\"text\":\"Split it into two actors\"},"
                        + "{\"id\":\"C\",\"text\":\"Leave the design as it is\"}]}";
            }
            return "{\"question\":\"Should the work continue?\",\"choices\":[]}";
        }
        if (last.contains("ASK-TALL")) return "PQ-TALL The work is done so far. Should I continue?";
        if (last.contains("ASK-CHOICES")) return "PQ-CHOICES There are three ways. A: keep one actor. B: split it into two actors. C: leave it. Which do you want?";
        if (last.contains("ASK-OPEN")) return "PQ-OPEN The work is done so far. Should I continue?";
        if (last.contains("ASK-BADFOLLOW")) return "PQ-BADFOLLOW Should I continue?";
        if (last.contains("ASK-BAD")) return "PQ-BAD hmm.";
        if (last.contains("HELLO-ONLY")) return "Hello.";
        if (last.contains("WIDE-SHOW")) return WIDE_ANSWER;
        if (last.contains("SCENARIO-A")) return CALLS_A;
        if (last.contains("SCENARIO-G4")) return GRAPH_G4;
        if (last.contains("SCENARIO-G3")) return GRAPH_G3;
        if (last.contains("SCENARIO-G2")) return GRAPH_G2;
        if (last.contains("SCENARIO-G")) return GRAPH_G;
        if (last.contains("SCENARIO-R")) return ASK_03;
        if (last.contains("SCENARIO-T")) return TOOLS_T;
        if (last.contains("TEXT (those lines):\n")) {
            String text = last.substring(last.indexOf("TEXT (those lines):\n") + "TEXT (those lines):\n".length());
            String quote = text.substring(0, Math.min(12, text.indexOf('\n') > 0 ? text.indexOf('\n') : text.length()));
            return "{\"proposals\":[{\"quote\":" + JSON.writeValueAsString(quote)
                    + ",\"problem\":\"REVIEWED-BY-CONVERSATION\",\"fix\":\"shorten it\"}]}";
        }
        // SCENARIO-X1: the reply is call markup in the text, then (after the note) a real call, then an answer.
        // SCENARIO-X2: every reply is call markup, so the turn must end with an error and never with the markup as its answer.
        if (last.contains("SCENARIO-X2") || (whole.contains("SCENARIO-X2") && last.contains("Your tool call was not understood"))) return MARKUP_X;
        if (last.contains("SCENARIO-X1")) return MARKUP_X;
        if (last.contains("Your tool call was not understood") && whole.contains("SCENARIO-X1")) return WRITE_X;
        if (last.contains("Tool result (write)") && whole.contains("SCENARIO-X1")) return "X1-DONE";
        if (last.contains("SCENARIO-M")) return WRITE_M;
        if (last.contains("Tool result (write)") && whole.contains("SCENARIO-M")) return READ_M;
        if (last.contains("Tool result (read)") && whole.contains("SCENARIO-M")) return "NATIVE-DONE\n" + last;
        // Echoes the tool results, so the check reads them in the final answer the conversation keeps.
        if (last.contains("Tool result (") && whole.contains("SCENARIO-T")) return "TOOLS-DONE\n" + last;
        if (last.contains("REPLY-ME")) return "R42 is the result.";
        // The tool preamble quotes "[reply to request ...", so this comes after the markers above.
        if (last.contains("[reply to request ") && !last.contains("Tool result")) {
            Matcher m = REPLY_ID.matcher(last);
            return ACCEPT.formatted(m.find() ? m.group(1) : "unknown");
        }
        if (last.contains("Tool result (accept_reply)")) {
            return "FINAL-FOR-PERSON: chat-03 answered R42. Please publish pojo-actor-distributed 1.1.0, then rebuild and restart.";
        }
        if (last.contains("Tool result (set_")) return "Done: the organization is set.";
        if (last.contains("Tool result (ask_chat)") && whole.contains("SCENARIO-R")) {
            return "Asked chat-03; its reply will start a turn of its own.";
        }
        return "OK. I will report back in 12 minutes.";
    }

    static void send(HttpExchange ex, int code, String contentType, byte[] body) throws java.io.IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(code, body.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(body); }
    }

    /** Keeps the image that came with a message, as the data URL it came as, in {@code <dir>/judged-<n>.txt}. */
    static void keepImage(JsonNode message, int n) throws java.io.IOException {
        StringBuilder urls = new StringBuilder();
        for (JsonNode part : message.path("content")) {
            if (part.has("image_url")) urls.append(part.path("image_url").path("url").asText()).append('\n');
        }
        Files.createDirectories(imageDir);
        Files.writeString(imageDir.resolve("judged-" + n + ".txt"), urls.toString());
    }

    static void handle(HttpExchange ex) throws Exception {
        if ("GET".equals(ex.getRequestMethod())) {
            send(ex, 200, "application/json",
                    "{\"object\":\"list\",\"data\":[{\"id\":\"fake\",\"object\":\"model\"}]}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        JsonNode req = JSON.readTree(ex.getRequestBody());
        JsonNode messages = req.path("messages");
        String last = messages.size() > 0 ? text(messages.get(messages.size() - 1)) : "";
        // The tool results that end the request, written as the text the <invoke> path sends them in.
        StringBuilder results = new StringBuilder();
        for (int i = messages.size() - 1; i >= 0 && "tool".equals(messages.get(i).path("role").asText()); i--) {
            JsonNode m = messages.get(i);
            results.insert(0, "Tool result (" + m.path("name").asText() + "):\n" + text(m) + "\n\n");
        }
        if (results.length() > 0) last = results.toString();
        boolean byDefinition = req.has("tools");
        StringBuilder whole = new StringBuilder();
        for (JsonNode m : messages) whole.append(text(m)).append(' ');
        if (last.contains("合格なら OK とだけ")) keepImage(messages.get(messages.size() - 1), judgements.incrementAndGet());
        String reply = answer(last, whole.toString());
        if (byDefinition && reply.contains("<invoke") && req.path("stream").asBoolean(false)) {
            StringBuilder sse = new StringBuilder();
            Matcher m = INVOKE.matcher(reply);
            int index = 0;
            while (m.find()) {
                ObjectNode args = JSON.createObjectNode();
                Matcher p = PARAMETER.matcher(m.group(2));
                while (p.find()) args.put(p.group(1), p.group(2));
                ObjectNode d = JSON.createObjectNode();
                ObjectNode c = d.putArray("choices").addObject();
                c.put("index", 0);
                ObjectNode call = c.putObject("delta").putArray("tool_calls").addObject();
                call.put("index", index).put("id", "call_" + System.nanoTime() + "_" + index).put("type", "function");
                call.putObject("function").put("name", m.group(1)).put("arguments", JSON.writeValueAsString(args));
                c.putNull("finish_reason");
                sse.append("data: ").append(JSON.writeValueAsString(d)).append("\n\n");
                index++;
            }
            sse.append("data: ").append(chunk(null, "tool_calls")).append("\n\n");
            appendUsage(sse, req, messages.size());
            sse.append("data: [DONE]\n\n");
            send(ex, 200, "text/event-stream", sse.toString().getBytes(StandardCharsets.UTF_8));
        } else if (req.path("stream").asBoolean(false)) {
            StringBuilder sse = new StringBuilder();
            sse.append("data: ").append(chunk(reply, null)).append("\n\n");
            sse.append("data: ").append(chunk(null, "stop")).append("\n\n");
            appendUsage(sse, req, messages.size());
            sse.append("data: [DONE]\n\n");
            send(ex, 200, "text/event-stream", sse.toString().getBytes(StandardCharsets.UTF_8));
        } else {
            ObjectNode body = JSON.createObjectNode();
            body.put("id", "x").put("object", "chat.completion").put("model", "fake");
            ObjectNode choice = body.putArray("choices").addObject();
            choice.put("index", 0).put("finish_reason", "stop");
            choice.putObject("message").put("role", "assistant").put("content", reply);
            body.putObject("usage").put("prompt_tokens", 1).put("completion_tokens", 1).put("total_tokens", 2);
            send(ex, 200, "application/json", JSON.writeValueAsBytes(body));
        }
    }

    /**
     * Ends a stream with the chunk that carries the request's token counts, as a server does when the request has
     * {@code stream_options.include_usage}: 1000 prompt tokens plus 100 for each message, so a turn's request is
     * larger than the turn before it by a known amount (the Tokens tab check).
     */
    static void appendUsage(StringBuilder sse, JsonNode req, int messageCount) throws Exception {
        if (!req.path("stream_options").path("include_usage").asBoolean(false)) return;
        ObjectNode d = JSON.createObjectNode();
        d.putArray("choices");
        int prompt = 1000 + 100 * messageCount;
        ObjectNode usage = d.putObject("usage");
        usage.put("prompt_tokens", prompt).put("completion_tokens", 5).put("total_tokens", prompt + 5);
        usage.putObject("prompt_tokens_details").put("cached_tokens", 0);
        sse.append("data: ").append(JSON.writeValueAsString(d)).append("\n\n");
    }

    static String chunk(String content, String finish) throws Exception {
        ObjectNode d = JSON.createObjectNode();
        ArrayNode choices = d.putArray("choices");
        ObjectNode c = choices.addObject();
        c.put("index", 0);
        ObjectNode delta = c.putObject("delta");
        if (content != null) delta.put("content", content);
        if (finish == null) c.putNull("finish_reason"); else c.put("finish_reason", finish);
        return JSON.writeValueAsString(d);
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 28978;
        if (args.length > 1) imageDir = Path.of(args[1]);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", ex -> {
            try {
                handle(ex);
            } catch (Exception e) {
                send(ex, 500, "text/plain", String.valueOf(e).getBytes(StandardCharsets.UTF_8));
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("ScriptedModelServer on 127.0.0.1:" + port);
    }
}
