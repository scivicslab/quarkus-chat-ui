import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The E2E check of a Claude Code conversation whose answer is shown as it is written (CodexOnAppServer_261229_oo01).
 *
 * <p>Usage: {@code java e2e/ClaudeStreamingCheck.java <port> <jar directory>}. The directory holds {@code app.jar},
 * {@code web-tools.jar}, {@code shell.jar}, {@code harness.jar} and {@code log-search.jar} of the version to check. The
 * program starts that version itself, twice and one after the other, on the port, which must be free; its files go to a
 * new directory {@code run-<time>} there. The first instance uses the real Claude Code with its account and a real
 * model. The second uses the real Claude Code with a model server inside this program, whose first answer to each
 * conversation goes wrong in the way the prompt names. One line {@code PASS} or {@code FAIL} per item; exit code 0 when
 * none failed.</p>
 */
public class ClaudeStreamingCheck {

    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
    static final AtomicInteger FAILURES = new AtomicInteger();

    static int port;
    static Path jars;
    static Path run;
    static Path work;
    static Process app;

    interface Item { void run() throws Exception; }

    record Event(long at, String type, String json) {
        /** The event's content, unescaped. */
        String content() {
            Matcher m = Pattern.compile("\"content\":\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
            if (!m.find()) return "";
            StringBuilder b = new StringBuilder();
            String s = m.group(1);
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c != '\\') { b.append(c); continue; }
                c = s.charAt(++i);
                switch (c) {
                    case 'n' -> b.append('\n');
                    case 't' -> b.append('\t');
                    case 'r' -> b.append('\r');
                    case 'u' -> { b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; }
                    default -> b.append(c);
                }
            }
            return b.toString();
        }
    }

    // ---- HTTP ----

    static String base() { return "http://127.0.0.1:" + port; }

    static String get(String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofSeconds(60)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    static String post(String path, String type, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofMinutes(5))
                .header("Content-Type", type).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    static String post(String path, String json) throws Exception { return post(path, "application/json", json); }

    static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    static void check(boolean ok, String what, String detail) {
        String tail = detail.length() > 1200 ? "…" + detail.substring(detail.length() - 1200) : detail;
        System.out.println((ok ? "PASS " : "FAIL ") + what + (ok ? "" : ": " + tail));
        if (!ok) FAILURES.incrementAndGet();
    }

    static int count(String text, String part) { return text.split(Pattern.quote(part), -1).length - 1; }

    // ---- One conversation ----

    static final class Chat {
        final String id;
        final String path;
        final List<Event> events = new CopyOnWriteArrayList<>();

        /** Makes conversation {@code id} with Claude Code, and listens to its stream. */
        Chat(String id) throws Exception {
            this.id = id;
            this.path = "/api/projects/project1/chats/" + id;
            post(path, "{}");
            post(path + "/provider", "{\"provider\":\"claude\"}");
            post(path + "/model", "{\"model\":\"haiku\"}");
            Thread.ofVirtual().start(() -> {
                try {
                    Pattern type = Pattern.compile("\"type\":\"(\\w+)\"");
                    HTTP.send(HttpRequest.newBuilder(URI.create(base() + path + "/chat/stream")).GET().build(),
                            HttpResponse.BodyHandlers.ofLines()).body().forEach(line -> {
                                Matcher m = type.matcher(line);
                                if (line.startsWith("data:") && m.find()) {
                                    events.add(new Event(System.nanoTime(), m.group(1), line));
                                }
                            });
                } catch (Exception | Error e) {
                    // The stream ends with the instance.
                }
            });
            Thread.sleep(500);
        }

        /** Sends one prompt, waits for the turn's end, and returns what the conversation holds after the prompt. */
        String turn(String text) throws Exception {
            events.clear();
            post(path + "/chat", "{\"text\":" + quote(text) + "}");
            boolean idle = false;
            for (int i = 0; i < 360 && !idle; i++) {
                Thread.sleep(500);
                idle = i > 4 && get(path + "/status").contains("\"busy\":false");
            }
            if (!idle) check(false, id + ": the turn ended within 3 minutes", get(path + "/status"));
            return after(text);
        }

        String after(String text) throws Exception {
            String all = get(path + "/conversation");
            int at = all.lastIndexOf(quote(text));
            return at < 0 ? "" : all.substring(at + quote(text).length());
        }

        /** What the pane shows as answers after each event, in the way app.js draws them. */
        List<String> screens() {
            List<String> screens = new ArrayList<>();
            StringBuilder confirmed = new StringBuilder();
            StringBuilder provisional = new StringBuilder();
            for (Event e : events) {
                switch (e.type()) {
                    case "answer_delta" -> provisional.append(e.content());
                    case "answer_snapshot" -> { provisional.setLength(0); provisional.append(e.content()); }
                    case "answer_retract", "result", "error" -> provisional.setLength(0);
                    case "delta" -> { provisional.setLength(0); confirmed.append(e.content()).append('\n'); }
                    default -> { continue; }
                }
                screens.add(confirmed.toString() + provisional);
            }
            return screens;
        }

        /** The I/O log's record of a turn of the newest session. */
        String trace(int turn) throws Exception {
            long session = newestSession();
            return session < 0 ? "" : get("/api/sessions/" + session + "/trace/" + turn);
        }

        /** The I/O log's entries about withdrawn text. The trace leaves them out, so the entries around it are read. */
        String retractions(int turn) throws Exception {
            long last = -1;
            Matcher m = Pattern.compile("\"id\"\\s*:\\s*(\\d+)").matcher(trace(turn));
            while (m.find()) last = Math.max(last, Long.parseLong(m.group(1)));
            StringBuilder found = new StringBuilder();
            for (long id = Math.max(1, last - 40); last > 0 && id <= last + 10; id++) {
                String entry = get("/api/sessions/" + newestSession() + "/entry/" + id);
                if (entry.contains("RETRACTED: ")) found.append(entry).append('\n');
            }
            return found.toString();
        }

        private long newestSession() throws Exception {
            Matcher m = Pattern.compile("\"sessionId\"\\s*:\\s*(\\d+)")
                    .matcher(get("/api/sessions?conversationSquadId=project1/chat-" + id));
            long newest = -1;
            while (m.find()) newest = Math.max(newest, Long.parseLong(m.group(1)));
            return newest;
        }
    }

    // ---- The instance ----

    static void start(Map<String, String> environment) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(ProcessHandle.current().info().command().orElse("java"), "-Xmx1g",
                "-Dquarkus.http.port=" + port,
                "-Dchat-ui.plugins=" + jars.resolve("web-tools.jar") + "," + jars.resolve("shell.jar") + ","
                        + jars.resolve("harness.jar"),
                "-Dchat-ui.panels=log-search=" + jars.resolve("log-search.jar"),
                "-Dchat-ui.iolog.db-path=" + run.resolve("iolog"),
                "-Dchat-ui.harness.session-dir=" + run.resolve("sessions"),
                "-jar", jars.resolve("app.jar").toString());
        builder.environment().putAll(environment);
        app = builder.directory(run.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(run.resolve("app.log").toFile())).start();
        for (int i = 0; i < 120; i++) {
            Thread.sleep(500);
            if (!app.isAlive()) throw new IllegalStateException("the instance ended; see " + run.resolve("app.log"));
            try {
                get("/api/projects/project1");
                post("/api/projects/project1/working-dir", "text/plain", work.toString());
                return;
            } catch (IOException notYet) {
                // Not listening yet.
            }
        }
        throw new IllegalStateException("the instance did not answer within a minute");
    }

    /** Stops the instance and returns the processes it had started that are still alive five seconds later. */
    static List<ProcessHandle> stop() throws Exception {
        if (app == null) return List.of();
        List<ProcessHandle> children = app.descendants().toList();
        app.destroy();
        app.waitFor();
        for (int i = 0; i < 10 && children.stream().anyMatch(ProcessHandle::isAlive); i++) Thread.sleep(500);
        List<ProcessHandle> left = children.stream().filter(ProcessHandle::isAlive).toList();
        left.forEach(ProcessHandle::destroy);
        return left;
    }

    static void together(Item... items) throws Exception {
        try (ExecutorService each = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> running = new ArrayList<>();
            for (Item item : items) running.add(each.submit(() -> { item.run(); return null; }));
            for (Future<?> f : running) {
                try {
                    f.get();
                } catch (Exception e) {
                    check(false, "the conversation could be checked", String.valueOf(e.getCause()));
                }
            }
        }
    }

    // ---- The model server of the second instance ----

    static final String PARTIAL = "FIRST part one, FIRST part two. ";
    static final String SECOND = "SECOND answer whole.";
    static final Map<String, AtomicInteger> REQUESTS = new ConcurrentHashMap<>();
    static final AtomicInteger IDS = new AtomicInteger();

    static void answer(HttpExchange exchange) throws IOException {
        try (exchange) {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!exchange.getRequestURI().getPath().endsWith("/messages")) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            String id = "msg_check" + IDS.incrementAndGet();
            if (!body.contains("\"stream\":true")) {
                byte[] whole = ("{\"id\":\"" + id + "\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"check\","
                        + "\"content\":[{\"type\":\"text\",\"text\":\"" + SECOND + "\"}],\"stop_reason\":\"end_turn\","
                        + "\"stop_sequence\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("content-type", "application/json");
                exchange.sendResponseHeaders(200, whole.length);
                exchange.getResponseBody().write(whole);
                return;
            }
            String mode = "plain";
            Matcher m = Pattern.compile("MODE-(\\w+)").matcher(body);
            while (m.find()) mode = m.group(1);
            boolean first = REQUESTS.computeIfAbsent(mode, k -> new AtomicInteger()).incrementAndGet() == 1;
            exchange.getResponseHeaders().add("content-type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            send(out, "message_start", "\"message\":{\"id\":\"" + id + "\",\"type\":\"message\",\"role\":\"assistant\","
                    + "\"model\":\"check\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,"
                    + "\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}");
            if (!first || mode.equals("plain")) {
                text(out, 0, SECOND);
                close(out, 0);
                end(out, "end_turn");
                return;
            }
            text(out, 0, PARTIAL);
            switch (mode) {
                case "overloaded" -> send(out, "error",
                        "\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}");
                case "later" -> {
                    close(out, 0);
                    text(out, 1, "BLOCKTWO unfinished");
                }
                case "retract" -> {
                    close(out, 0);
                    end(out, "tool_use");    // promises a tool call and holds none
                }
                default -> { }               // "cut": the connection ends here
            }
        }
    }

    static void send(OutputStream out, String type, String fields) throws IOException {
        out.write(("event: " + type + "\ndata: {\"type\":\"" + type + "\"" + (fields.isEmpty() ? "" : "," + fields)
                + "}\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** One text block, in two pieces a moment apart, left open. */
    static void text(OutputStream out, int index, String text) throws IOException {
        send(out, "content_block_start", "\"index\":" + index + ",\"content_block\":{\"type\":\"text\",\"text\":\"\"}");
        for (String piece : List.of(text.substring(0, text.length() / 2), text.substring(text.length() / 2))) {
            send(out, "content_block_delta", "\"index\":" + index + ",\"delta\":{\"type\":\"text_delta\",\"text\":\""
                    + piece + "\"}");
            try { Thread.sleep(300); } catch (InterruptedException e) { throw new IOException(e); }
        }
    }

    static void close(OutputStream out, int index) throws IOException {
        send(out, "content_block_stop", "\"index\":" + index);
    }

    static void end(OutputStream out, String reason) throws IOException {
        send(out, "message_delta", "\"delta\":{\"stop_reason\":\"" + reason + "\",\"stop_sequence\":null},"
                + "\"usage\":{\"output_tokens\":5}");
        send(out, "message_stop", "");
    }

    // ---- The items ----

    static void longAnswer() throws Exception {
        Chat chat = new Chat("a1");
        String held = chat.turn("Write the numbers from 1 to 150 as English words, one per line, in your reply itself, "
                + "without running anything.");
        List<Event> pieces = chat.events.stream().filter(e -> e.type().equals("answer_delta")).toList();
        double seconds = pieces.isEmpty() ? 0 : (pieces.getLast().at() - pieces.getFirst().at()) / 1e9;
        check(pieces.size() >= 10 && seconds > 1, "1 the answer is shown as it is written (" + pieces.size()
                + " pieces over " + String.format("%.1f", seconds) + " s)", held);
        List<String> screens = chat.screens();
        String screen = screens.isEmpty() ? "" : screens.getLast();
        long most = screens.stream().mapToInt(s -> count(s.toLowerCase(), "seventy-seven")).max().orElse(0);
        check(most == 1 && count(screen.toLowerCase(), "seventy-seven") == 1
                && count(held.toLowerCase(), "seventy-seven") == 1,
                "2 the answer's text is once on the screen and once in the conversation", screen + " / " + held);
        check(Pattern.compile("\"promptTokens\":[1-9]").matcher(chat.trace(1)).find(), "3 the token count is reported",
                chat.trace(1));
    }

    static void ownTool() throws Exception {
        Chat chat = new Chat("b1");
        String mark = "MARK" + (1000 + (int) (Math.random() * 9000));
        String held = chat.turn("First write the sentence `I run it now.` Then run the shell command `echo " + mark
                + " | rev` once, with your own Bash tool. Then reply with its output alone.");
        String reversed = new StringBuilder(mark).reverse().toString();
        String trace = chat.trace(1);
        Files.writeString(run.resolve("trace-tool.json"), trace);
        long uses = chat.events.stream().filter(e -> e.type().equals("tool_use")).count();
        long results = chat.events.stream().filter(e -> e.type().equals("tool_result")).count();
        int recorded = count(trace, "\"toolName\":\"Bash\"");
        check(held.contains(reversed) && recorded == 1, "3 Claude Code's own tool call and its result are recorded once",
                "events " + uses + "/" + results + ", recorded " + recorded + ", " + held + " / " + trace);
    }

    static void ownTurn() throws Exception {
        Chat chat = new Chat("c1");
        chat.turn("Run the shell command `sleep 12; echo PERSIMMON | rev` with your own Bash tool and run_in_background true. "
                + "Do not wait for it: reply STARTED at once. When you are told that it ended, read its output and write "
                + "five sentences about persimmons, the first of which holds its output.");
        for (int i = 0; i < 120 && !lastScreen(chat).contains("NOMMISREP"); i++) Thread.sleep(500);
        Thread.sleep(8000);
        String screen = lastScreen(chat);
        String held = get(chat.path + "/conversation");
        long bubbles = chat.events.stream().filter(e -> e.type().equals("delta")).count();
        check(count(screen, "NOMMISREP") == 1 && count(held, "NOMMISREP") == 1 && bubbles <= 3,
                "2 the text of a turn Claude Code starts by itself is once on the screen and once in the conversation ("
                + bubbles + " bubbles)", screen + " / " + held);
    }

    static String lastScreen(Chat chat) {
        List<String> screens = chat.screens();
        return screens.isEmpty() ? "" : screens.getLast();
    }

    /** One conversation whose first answer goes wrong; {@code stays} and {@code goes} are parts of that answer. */
    static void wrong(String item, String mode, String stays, String goes) throws Exception {
        Chat chat = new Chat(mode);
        String held = chat.turn("MODE-" + mode);
        List<String> screens = chat.screens();
        String screen = lastScreen(chat);
        boolean shown = screens.stream().anyMatch(s -> s.contains(goes));
        boolean ok = shown && !screen.contains(goes) && !held.contains(goes)
                && count(screen, SECOND) == 1 && count(held, SECOND) == 1
                && (stays == null || count(screen, stays) == 1 && count(held, stays) == 1);
        String log = chat.retractions(1);
        check(ok, item + " (" + mode + ")", "shown " + shown + ", screens " + screens + " / " + held);
        check(log.contains(goes), item + " (" + mode + "): the I/O log keeps the text", log + " / " + chat.trace(1));
    }

    public static void main(String[] args) throws Exception {
        port = Integer.parseInt(args[0]);
        jars = Path.of(args[1]).toAbsolutePath();
        new ServerSocket(port).close();    // fails when an instance is there already
        run = Files.createDirectory(jars.resolve("run-" + System.currentTimeMillis()));
        work = Files.createDirectory(run.resolve("work"));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (app != null && app.isAlive()) {
                app.descendants().forEach(ProcessHandle::destroy);
                app.destroy();
            }
        }));
        System.out.println("files: " + run);

        start(Map.of());
        together(ClaudeStreamingCheck::longAnswer, ClaudeStreamingCheck::ownTool, ClaudeStreamingCheck::ownTurn);
        stop();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", ClaudeStreamingCheck::answer);
        server.start();
        start(Map.of("ANTHROPIC_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort(),
                "ANTHROPIC_AUTH_TOKEN", "none", "CLAUDE_CONFIG_DIR", run.resolve("claude").toString(),
                "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1"));
        String gone = "4 after a break in the text, only the second answer is left";
        together(() -> wrong(gone, "cut", null, "FIRST part"), () -> wrong(gone, "overloaded", null, "FIRST part"),
                () -> wrong("5 the text completed before the break stays", "later", PARTIAL.trim(), "BLOCKTWO"),
                () -> wrong("6 a withdrawn answer goes, and the second is left", "retract", null, "FIRST part"));
        stop();
        server.stop(0);

        System.out.println(FAILURES.get() == 0 ? "ALL PASSED" : FAILURES.get() + " FAILED");
        System.exit(FAILURES.get() == 0 ? 0 : 1);
    }
}
