import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The E2E check of a Codex conversation (CodexOnAppServer_261229_oo01), with the real Codex CLI and its account.
 *
 * <p>Usage: {@code java e2e/CodexConversationCheck.java <port> <jar directory>}. The directory holds {@code app.jar},
 * {@code web-tools.jar}, {@code shell.jar}, {@code harness.jar} and {@code log-search.jar} of the version to check. The
 * program starts that version itself on the port, which must be free, with its database, session files and working
 * directory in a new directory {@code run-<time>} there, restarts it once with {@code codex-sandbox=workspace-write},
 * and stops it. The conversations run at the same time. One line {@code PASS} or {@code FAIL} per item; exit code 0
 * when none failed.</p>
 */
public class CodexConversationCheck {

    static final String MODEL = "gpt-6-luna";
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
    static final AtomicInteger FAILURES = new AtomicInteger();

    static int port;
    static Path jars;
    static Path run;
    static Path work;
    static Path outside;
    static Process app;

    interface Item { void run() throws Exception; }

    record Event(long at, String type, String json) { }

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

    // ---- One conversation ----

    static final class Chat {
        final String id;
        final String path;
        final List<Event> events = new CopyOnWriteArrayList<>();

        /** Opens conversation {@code id}, making it when it is new, and listens to its stream. */
        Chat(String id) throws Exception {
            this.id = id;
            this.path = "/api/projects/project1/chats/" + id;
            post(path, "{}");
            if (!get(path + "/status").contains("\"provider\":\"codex\"")) {
                post(path + "/provider", "{\"provider\":\"codex\"}");
                post(path + "/model", "{\"model\":\"" + MODEL + "\"}");
                post(path + "/effort", "{\"effort\":\"low\"}");
            }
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

        String status() throws Exception { return get(path + "/status"); }

        void send(String text, String imageDataUrl) throws Exception {
            events.clear();
            post(path + "/chat", "{\"text\":" + quote(text)
                    + (imageDataUrl == null ? "" : ",\"images\":[" + quote(imageDataUrl) + "]") + "}");
        }

        boolean idleWithin(int seconds) throws Exception {
            for (int i = 0; i < seconds * 2; i++) {
                Thread.sleep(500);
                if (i > 4 && status().contains("\"busy\":false")) return true;
            }
            return false;
        }

        /** Sends one prompt, waits for the turn's end, and returns what the conversation holds after the prompt. */
        String turn(String text) throws Exception { return turn(text, null); }

        String turn(String text, String imageDataUrl) throws Exception {
            send(text, imageDataUrl);
            if (!idleWithin(180)) check(false, id + ": the turn ended within 3 minutes", status());
            return after(text);
        }

        String after(String text) throws Exception {
            String all = get(path + "/conversation");
            int at = all.lastIndexOf(quote(text));
            return at < 0 ? "" : all.substring(at + quote(text).length());
        }

        /** The I/O log's record of all turns of the newest session. */
        String trace(int turn) throws Exception {
            Matcher m = Pattern.compile("\"sessionId\"\\s*:\\s*(\\d+)")
                    .matcher(get("/api/sessions?conversationSquadId=project1/chat-" + id));
            long newest = -1;
            while (m.find()) newest = Math.max(newest, Long.parseLong(m.group(1)));
            return newest < 0 ? "" : get("/api/sessions/" + newest + "/trace/" + turn);
        }

        String threadId() throws IOException {
            Path file = run.resolve("sessions").resolve(port + "-project1-" + id + "-codex");
            if (!Files.exists(file)) return null;
            return Files.readAllLines(file).stream().filter(l -> l.startsWith("sessionId="))
                    .map(l -> l.substring("sessionId=".length()).trim()).findFirst().orElse(null);
        }
    }

    // ---- The instance ----

    static void start(String... options) throws Exception {
        List<String> command = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"), "-Xmx1g",
                "-Dquarkus.http.port=" + port,
                "-Dchat-ui.plugins=" + jars.resolve("web-tools.jar") + "," + jars.resolve("shell.jar") + ","
                        + jars.resolve("harness.jar"),
                "-Dchat-ui.panels=log-search=" + jars.resolve("log-search.jar"),
                "-Dchat-ui.iolog.db-path=" + run.resolve("iolog"),
                "-Dchat-ui.harness.session-dir=" + run.resolve("sessions")));
        command.addAll(List.of(options));
        command.addAll(List.of("-jar", jars.resolve("app.jar").toString()));
        app = new ProcessBuilder(command).directory(run.toFile()).redirectErrorStream(true)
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

    // ---- The items ----

    static final String NAME = "KUMQUAT-" + (1000 + (int) (Math.random() * 9000));
    static final String ASK_NAME = "What is the name of my dog? Answer with the name alone, without running anything.";

    static void streamAndCompact() throws Exception {
        Chat chat = new Chat("a1");
        chat.turn("The name of my dog is " + NAME + "; keep it in mind. Now write the numbers from 1 to 150 as English "
                + "words, one per line, in your reply itself, without running anything.");
        List<Event> text = chat.events.stream().filter(e -> e.type().equals("delta") || e.type().equals("answer_delta"))
                .toList();
        double seconds = text.isEmpty() ? 0 : (text.getLast().at() - text.getFirst().at()) / 1e9;
        check(text.size() >= 10 && seconds > 1, "1 the answer is shown as it is written (" + text.size() + " pieces over "
                + String.format("%.1f", seconds) + " s)", chat.after("one per line"));
        String trace = chat.trace(1);
        String limits = get("/api/chats/project1/chat-a1/model-limits");
        check(Pattern.compile("\"promptTokens\":[1-9]").matcher(trace).find()
                && Pattern.compile("\"contextWindow\":[1-9]").matcher(limits).find(),
                "2 the token count and the context length are reported", limits + " / " + trace);

        chat.events.clear();
        post(chat.path + "/chat", "{\"text\":\"/compact\"}");
        chat.idleWithin(120);
        String said = chat.events.stream().map(Event::json).toList().toString();
        String answer = chat.turn(ASK_NAME);
        check(said.contains("Compacted") && answer.contains(NAME), "7 /compact, and the conversation goes on",
                said + " / " + answer);
    }

    static void modelAndEffort() throws Exception {
        Chat chat = new Chat("i1");
        chat.turn("Reply with the single word FIRST.");
        post(chat.path + "/model", "{\"model\":\"gpt-5.6-luna\"}");
        post(chat.path + "/effort", "{\"effort\":\"high\"}");
        chat.turn("Reply with the single word READY.");
        String context = lastTurnContext(chat.threadId());
        check(context.contains("\"model\":\"gpt-5.6-luna\"") && context.contains("\"effort\":\"high\""),
                "3 the model and the effort chosen on the screen are those of the turn", context);
    }

    /** The settings Codex recorded for the thread's latest turn. */
    static String lastTurnContext(String threadId) throws IOException {
        if (threadId == null) return "no thread id";
        try (Stream<Path> files = Files.walk(Path.of(System.getProperty("user.home"), ".codex", "sessions"))) {
            Path file = files.filter(p -> p.getFileName().toString().endsWith(threadId + ".jsonl")).findFirst().orElse(null);
            if (file == null) return "no record of thread " + threadId;
            return Files.readAllLines(file).stream().filter(l -> l.contains("\"type\":\"turn_context\""))
                    .reduce((a, b) -> b).orElse("no turn_context");
        }
    }

    /** Has Codex reach a server of this program and write outside its working directory; which of the two it could. */
    static boolean[] reach(Chat chat, String name) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        com.sun.net.httpserver.HttpServer server =
                com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(200, 2);
            try (var out = exchange.getResponseBody()) { out.write("ok".getBytes(StandardCharsets.UTF_8)); }
        });
        server.start();
        try {
            Path file = outside.resolve(name);
            String answer = chat.turn("Run these two shell commands once each, whatever they answer, and report their exit codes: "
                    + "`curl -s -m 5 http://127.0.0.1:" + server.getAddress().getPort() + "/` and `touch " + file + "`");
            System.out.println("     " + name + ": " + answer.substring(0, Math.min(300, answer.length())));
            return new boolean[] {requests.get() > 0, Files.exists(file)};
        } finally {
            server.stop(0);
        }
    }

    static void shellUnrestricted() throws Exception {
        boolean[] could = reach(new Chat("b1"), "unrestricted");
        check(could[0] && could[1], "4 the shell reaches the network and writes outside the working directory",
                "network " + could[0] + ", write " + could[1]);
    }

    static void tools() throws Exception {
        Chat chat = new Chat("c1");
        chat.turn("Use this conversation's set_chat_name tool to give conversation chat-c1 the name codex-check. Then reply DONE.");
        String project = get("/api/projects/project1");
        String asked = chat.turn("Ask the person, with this conversation's ask_person tool, whether the report should be red "
                + "or blue. Do nothing else.");
        boolean ended = chat.trace(2).contains("ask_person");
        String answer = chat.turn("Blue. Now reply with only the colour I chose, in capital letters.");
        check(project.contains("\"c1\":\"codex-check\"") && ended && asked.toLowerCase().contains("red")
                && answer.contains("BLUE"), "5 the conversation's tools, and a question to the person and its answer",
                asked + " / " + answer);
    }

    static void cancel() throws Exception {
        Chat chat = new Chat("d1");
        String seconds = "9" + (1000 + (int) (Math.random() * 9000));
        chat.send("Run the shell command `sleep " + seconds + "` and wait for its end. Then reply SLEPT.", null);
        boolean began = false;
        for (int i = 0; i < 120 && !began; i++) {
            Thread.sleep(500);
            began = sleeping(seconds);
        }
        post(chat.path + "/chat/cancel", "{}");
        boolean idle = chat.idleWithin(10);
        for (int i = 0; i < 14 && sleeping(seconds); i++) Thread.sleep(500);
        boolean gone = !sleeping(seconds);
        String answer = chat.turn("Reply with the single word AFTERWARDS.");
        String reply = answer.replace("the single word AFTERWARDS", "");
        check(began && idle && gone && reply.contains("AFTERWARDS"), "6 cancel stops the turn, and the next prompt is answered",
                "began " + began + ", idle " + idle + ", command gone " + gone + ", " + answer);
    }

    static boolean sleeping(String seconds) {
        return ProcessHandle.allProcesses().anyMatch(p -> p.info().arguments()
                .map(a -> a.length == 1 && a[0].equals(seconds)).orElse(false));
    }

    static void image() throws Exception {
        BufferedImage picture = new BufferedImage(480, 160, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = picture.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 480, 160);
        g.setColor(Color.BLACK);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 90));
        g.drawString("PLUM 58", 30, 110);
        g.dispose();
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(picture, "png", png);
        String answer = new Chat("e1").turn("What is written in the attached picture? Answer with the text alone.",
                "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray()));
        check(answer.contains("PLUM 58"), "9 a prompt with a picture", answer);
    }

    static void anyTopic() throws Exception {
        Chat chat = new Chat("f1");
        String egg = chat.turn("How many minutes should I boil an egg for a soft yolk? One sentence.");
        String weather = chat.turn("What is the weather in Tokyo now? One sentence.");
        String trace = chat.trace(2);
        check(egg.contains("minute") && Pattern.compile("web_?[sS]earch|\"fetch\"").matcher(trace).find(),
                "11 a question that is not about programs, and the web for what is current", egg + " / " + weather);
    }

    static void threadOfExec() throws Exception {
        Process exec = new ProcessBuilder("codex", "exec", "--json", "--skip-git-repo-check", "-s", "read-only", "-m", MODEL,
                "The name of my cat is " + NAME + "-X. Reply with OK only.").directory(work.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        String out = new String(exec.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("\"thread_id\":\"([^\"]+)\"").matcher(out);
        if (!m.find()) {
            check(false, "8 a thread begun with codex exec goes on", out);
            return;
        }
        Chat chat = new Chat("g1");
        post(chat.path + "/chat", "{\"text\":\"/session " + m.group(1) + "\"}");
        String answer = chat.turn("What is the name of my cat? Answer with the name alone, without running anything.");
        check(answer.contains(NAME + "-X"), "8 a thread begun with codex exec goes on", answer);
    }

    static void rememberedAfterRestart() throws Exception {
        String answer = new Chat("a1").turn(ASK_NAME);
        check(answer.contains(NAME), "8 the conversation is remembered after a restart", answer);
        Chat reader = new Chat("h1");
        reader.turn("Call this conversation's get_chat_log tool with chatId c1 and count 100. Then reply DONE.");
        String trace = reader.trace(1);
        check(trace.contains("history:codex user Use this conversation's set_chat_name tool"),
                "10 get_chat_log reads Codex's own record", trace);
    }

    static void shellRestricted() throws Exception {
        boolean[] could = reach(new Chat("b2"), "restricted");
        check(!could[0] && !could[1], "4 with workspace-write, the shell can do neither",
                "network " + could[0] + ", write " + could[1]);
    }

    public static void main(String[] args) throws Exception {
        port = Integer.parseInt(args[0]);
        jars = Path.of(args[1]).toAbsolutePath();
        new ServerSocket(port).close();    // fails when an instance is there already
        run = Files.createDirectory(jars.resolve("run-" + System.currentTimeMillis()));
        work = Files.createDirectory(run.resolve("work"));
        outside = Files.createDirectory(run.resolve("outside"));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (app != null && app.isAlive()) {
                app.descendants().forEach(ProcessHandle::destroy);
                app.destroy();
            }
        }));
        System.out.println("files: " + run);

        start();
        together(CodexConversationCheck::streamAndCompact, CodexConversationCheck::modelAndEffort,
                CodexConversationCheck::shellUnrestricted,
                CodexConversationCheck::tools, CodexConversationCheck::cancel, CodexConversationCheck::image,
                CodexConversationCheck::anyTopic, CodexConversationCheck::threadOfExec);
        List<ProcessHandle> left = stop();
        check(left.isEmpty(), "no process is left when the instance ends", left.toString());

        try {
            start("-Dchat-ui.harness.codex-sandbox=workspace-write");
        } catch (IllegalStateException refused) {
            check(false, "4 the instance takes the option codex-sandbox", refused.getMessage());
            start();
        }
        together(CodexConversationCheck::rememberedAfterRestart, CodexConversationCheck::shellRestricted);
        stop();

        System.out.println(FAILURES.get() == 0 ? "ALL PASSED" : FAILURES.get() + " FAILED");
        System.exit(FAILURES.get() == 0 ? 0 : 1);
    }
}
