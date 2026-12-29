import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.playwright.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The E2E check of a Claude Code or Codex CLI that is not installed (MissingCliError_261229_oo01).
 *
 * <pre>
 * java -cp ~/works/w206-e2e-test/target/w206-e2e-test-1.0.0-shaded.jar e2e/MissingCliCheck.java &lt;port&gt; &lt;jar directory&gt;
 * </pre>
 *
 * <p>The directory holds {@code app.jar}, {@code web-tools.jar}, {@code shell.jar}, {@code harness.jar} and
 * {@code log-search.jar} of the version to check. The program starts that version itself on the port, which must be
 * free, three times over the same database: with this program's PATH, where the real {@code claude} and {@code codex}
 * are installed and logged in; with a PATH that holds neither; and with this program's PATH again. It is the
 * conversations' local model server too. One line {@code PASS} or {@code FAIL} per item; exit code 0 when none
 * failed.</p>
 */
public class MissingCliCheck {

    /** What is checked for each CLI. */
    record Cli(String kind, String name, String command, String login, String model) {
        String title() { return name + " is not installed"; }

        String detail() throws IOException {
            return "The command \"" + command + "\" was not found in the PATH of quarkus-chat-ui on "
                    + InetAddress.getLocalHost().getHostName() + ". Install " + name + " on that machine, " + login
                    + ", and try again.";
        }

        String text() throws IOException { return title() + ". " + detail(); }
    }

    static final List<Cli> CLIS = List.of(
            new Cli("claude", "Claude Code CLI", "claude", "start \"claude\" and run \"/login\"", "haiku"),
            new Cli("codex", "Codex CLI", "codex", "run \"codex login\"", "gpt-6-luna"));

    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
    static final AtomicInteger FAILURES = new AtomicInteger();
    /** The last message of every request the local model was sent. */
    static final List<String> ASKED = new CopyOnWriteArrayList<>();

    static int port;
    static int modelPort;
    static Path jars;
    static Path run;
    static Process app;

    static void check(boolean ok, String what, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + what + (ok ? "" : ": " + detail));
        if (!ok) FAILURES.incrementAndGet();
    }

    // ---- HTTP ----

    static String rest(String method, String path, String type, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofMinutes(2))
                .header("Content-Type", type).method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    static String get(String path) throws Exception { return rest("GET", path, "application/json", ""); }

    static JsonNode post(String path, String json) throws Exception {
        return JSON.readTree(rest("POST", path, "application/json", json));
    }

    interface Condition { boolean holds() throws Exception; }

    static boolean within(int seconds, Condition c) throws Exception {
        for (int i = 0; i < seconds * 5; i++) {
            if (c.holds()) return true;
            Thread.sleep(200);
        }
        return c.holds();
    }

    static String chat(String project, String id) { return "/api/projects/" + project + "/chats/" + id; }

    static String provider(String project, String id) throws Exception {
        return JSON.readTree(get(chat(project, id) + "/status")).path("provider").asText();
    }

    static void say(String project, String id, String text) throws Exception {
        post(chat(project, id) + "/chat", JSON.writeValueAsString(JSON.createObjectNode().put("text", text)));
    }

    // ---- The local model: "RUN <tool> <json>" is answered with that tool call, anything else with OK. ----

    static void serveModel() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try (ex) {
                answer(ex);
            } catch (Exception e) {
                System.out.println("model server: " + e);
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        modelPort = server.getAddress().getPort();
    }

    static void answer(HttpExchange ex) throws Exception {
        byte[] in = ex.getRequestBody().readAllBytes();
        String path = ex.getRequestURI().getPath();
        if (path.endsWith("/models")) {
            send(ex, "application/json", "{\"object\":\"list\",\"data\":[{\"id\":\"main\"}]}");
            return;
        }
        if (!path.endsWith("/chat/completions")) {
            ex.sendResponseHeaders(404, -1);
            return;
        }
        JsonNode request = JSON.readTree(in);
        JsonNode last = request.get("messages").get(request.get("messages").size() - 1);
        String text = last.get("content").isTextual() ? last.get("content").asText() : last.get("content").toString();
        ASKED.add(text);
        if (!request.path("stream").asBoolean(false)) {
            send(ex, "application/json", "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":"
                    + "{\"role\":\"assistant\",\"content\":\"NONE\"}}]}");
            return;
        }
        ObjectNode delta = JSON.createObjectNode();
        int at = last.path("role").asText().equals("user") ? text.indexOf("RUN ") : -1;
        if (at >= 0 && request.has("tools")) {
            String[] call = text.substring(at + 4).strip().split(" ", 2);
            ObjectNode c = delta.putArray("tool_calls").addObject().put("index", 0).put("id", "call_" + System.nanoTime())
                    .put("type", "function");
            c.putObject("function").put("name", call[0]).put("arguments", call[1].lines().findFirst().orElse("{}"));
        } else {
            delta.put("content", "OK");
        }
        send(ex, "text/event-stream", "data: {\"choices\":[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"" + (delta.has("content") ? "stop" : "tool_calls")
                + "\"}]}\n\ndata: [DONE]\n\n");
    }

    static void send(HttpExchange ex, String type, String body) throws IOException {
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(200, out.length);
        ex.getResponseBody().write(out);
    }

    // ---- The instance ----

    static void start(String path) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(ProcessHandle.current().info().command().orElse("java"), "-Xmx1g",
                "-Dquarkus.http.port=" + port,
                "-Dchat-ui.plugins=" + jars.resolve("web-tools.jar") + "," + jars.resolve("shell.jar") + ","
                        + jars.resolve("harness.jar"),
                "-Dchat-ui.panels=log-search=" + jars.resolve("log-search.jar"),
                "-Dchat-ui.servers=http://127.0.0.1:" + modelPort, "-Dchat-ui.default-model=main",
                "-Dchat-ui.iolog.db-path=" + run.resolve("iolog"),
                "-Dchat-ui.harness.session-dir=" + run.resolve("sessions"),
                "-jar", jars.resolve("app.jar").toString());
        builder.environment().put("PATH", path);
        app = builder.directory(run.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(run.resolve("app.log").toFile())).start();
        boolean up = within(60, () -> {
            if (!app.isAlive()) throw new IllegalStateException("the instance ended; see " + run.resolve("app.log"));
            try {
                return !get("/api/projects/project1").isEmpty();
            } catch (IOException notYet) {
                return false;
            }
        });
        if (!up) throw new IllegalStateException("the instance did not answer within a minute");
        rest("POST", "/api/projects/project1/working-dir", "text/plain", run.resolve("work").toString());
    }

    static void stop() throws Exception {
        if (app == null) return;
        List<ProcessHandle> children = app.descendants().toList();
        app.destroy();
        app.waitFor();
        within(5, () -> children.stream().noneMatch(ProcessHandle::isAlive));
        children.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroy);
    }

    // ---- The items ----

    interface Item { void run(Cli cli) throws Exception; }

    /** Runs the item for both CLIs at the same time. */
    static void both(Item item) throws Exception {
        try (ExecutorService each = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> running = new ArrayList<>();
            for (Cli cli : CLIS) running.add(each.submit(() -> { item.run(cli); return null; }));
            for (Future<?> f : running) {
                try {
                    f.get();
                } catch (Exception e) {
                    check(false, "the item could be checked", String.valueOf(e.getCause()));
                }
            }
        }
    }

    /** The project whose Default model is the CLI's; made while the CLI is there. */
    static String projectOf(Cli cli) { return cli.kind().equals("claude") ? "project2" : "project3"; }

    static String ask(Cli cli, String id) throws Exception {
        String before = get(chat("project1", id) + "/conversation");
        say("project1", id, "Reply with the single word READY, without running anything.");
        within(120, () -> get(chat("project1", id) + "/conversation").length() > before.length() + 100
                && get(chat("project1", id) + "/status").contains("\"busy\":false"));
        return get(chat("project1", id) + "/conversation").substring(Math.max(0, before.length() - 2));
    }

    /** With both CLIs there: a conversation on each that has answered, and a project with each as its Default model. */
    static void prepare(Cli cli) throws Exception {
        post(chat("project1", "k-" + cli.kind()), "{}");
        post(chat("project1", "k-" + cli.kind()) + "/provider", "{\"provider\":\"" + cli.kind() + "\"}");
        post(chat("project1", "k-" + cli.kind()) + "/model", "{\"model\":\"" + cli.model() + "\"}");
        String answer = ask(cli, "k-" + cli.kind());
        check(answer.contains("READY\""), "0 " + cli.kind() + ": with the CLI the conversation answers", answer);
        String set = rest("POST", "/api/projects/" + projectOf(cli) + "/default-model", "text/plain", cli.kind() + "/" + cli.model());
        check(set.contains("\"ok\""), "0 " + cli.kind() + ": with the CLI it can be the Default model", set);
    }

    /** Waits for the dialog, closes it, and returns its title and text; an empty string when none came. */
    static String dialog(Page page) {
        try {
            page.waitForFunction("() => document.getElementById('ext-dialog-overlay').style.display !== 'none'", null,
                    new Page.WaitForFunctionOptions().setTimeout(8_000));
        } catch (TimeoutError none) {
            return "";
        }
        String shown = page.textContent("#ext-dialog-title") + ". " + page.textContent("#ext-dialog-body");
        page.click("#ext-dialog-close");
        return shown;
    }

    static Page open(Browser browser, String project, String id, String perspective) {
        BrowserContext ctx = browser.newContext(new Browser.NewContextOptions().setViewportSize(1400, 900));
        ctx.addInitScript("localStorage.setItem('chat-ui-last-project','" + project + "');"
                + "localStorage.setItem('chat-ui-last-chat','" + id + "');"
                + "localStorage.setItem('chat-ui-perspective','" + perspective + "');"
                + "localStorage.setItem('chat-ui-perspective-project','" + project + "');");
        Page page = ctx.newPage();
        page.navigate("http://127.0.0.1:" + port + "/");
        page.waitForFunction("() => document.querySelectorAll('#provider-select option').length > 1");
        return page;
    }

    static void onScreen(Cli cli) throws Exception {
        String s = " " + cli.kind() + ": ";
        try (Playwright pw = Playwright.create(); Browser browser = pw.chromium().launch()) {
            String id = "s-" + cli.kind();
            post(chat("project1", id), "{}");
            Page page = open(browser, "project1", id, "chat");
            page.waitForFunction("() => document.getElementById('provider-select').value.startsWith('openai-compat')");
            page.selectOption("#right-tab-select", "settings");
            page.selectOption("#provider-select", cli.kind());
            String shown = dialog(page);
            check(shown.equals(cli.text()), "1" + s + "choosing it as the provider shows the dialog", "shown: " + shown);
            page.waitForTimeout(500);
            check(page.inputValue("#provider-select").startsWith("openai-compat") && provider("project1", id).equals("openai-compat"),
                    "1" + s + "the conversation and the list stay on Local LLM",
                    page.inputValue("#provider-select") + " / " + provider("project1", id));

            Page k = open(browser, "project1", "k-" + cli.kind(), "chat");
            k.waitForFunction("kind => document.getElementById('provider-select').value.startsWith(kind)", cli.kind());
            k.fill("#prompt-input", "Reply with the single word READY.");
            k.click("#send-btn");
            shown = dialog(k);
            check(shown.equals(cli.text()), "4" + s + "a prompt to a conversation whose CLI is gone shows the dialog", "shown: " + shown);
            // Once for the prompt of fromConversations, and once for this one.
            String told = JSON.writeValueAsString("Error: " + cli.text());
            check(within(5, () -> JSON.readTree(get(chat("project1", "k-" + cli.kind()) + "/conversation")).toString()
                            .split(java.util.regex.Pattern.quote(told), -1).length == 3),
                    "4" + s + "the conversation holds the same text for each of the two prompts",
                    get(chat("project1", "k-" + cli.kind()) + "/conversation"));

            Page p = open(browser, projectOf(cli), "01", "project");
            p.waitForSelector("#projectprop-add-chat");
            p.click("#projectprop-add-chat");
            shown = dialog(p);
            check(shown.equals(cli.text()), "5" + s + "a new conversation of a project with it as Default model shows the dialog", "shown: " + shown);
            check(within(5, () -> get("/api/projects/" + projectOf(cli) + "/chats").contains("\"02\""))
                    && provider(projectOf(cli), "02").equals("openai-compat"), "5" + s + "the new conversation is on Local LLM",
                    get("/api/projects/" + projectOf(cli) + "/chats"));

            // Codex tells its models itself, so without it the lists hold none of its models: the request is sent directly.
            if (!cli.kind().equals("claude")) {
                String refused = rest("POST", "/api/projects/project1/default-model", "text/plain", cli.kind() + "/" + cli.model());
                check(JSON.readTree(refused).path("message").asText().equals(cli.text()),
                        "2" + s + "it is refused as the Default model, with the text", refused);
                return;
            }
            Page q = open(browser, "project1", "01", "project");
            for (String which : List.of("default-model", "helper-model")) {
                String field = "#projectprop-" + which;
                q.waitForFunction("f => { const l = document.querySelector(f); return !l.disabled && l.options.length > 2; }", field);
                q.selectOption(field, cli.kind() + "/" + cli.model());
                shown = dialog(q);
                check(shown.equals(cli.text()), "2" + s + "choosing it as the " + which + " shows the dialog", "shown: " + shown);
                q.waitForTimeout(1_000);
                check(q.inputValue(field).isEmpty(), "2" + s + "the " + which + " stays as it was", q.inputValue(field));
            }
        }
    }

    /** A tool call made by a conversation on the local model. */
    static void fromConversations(Cli cli) throws Exception {
        String s = " " + cli.kind() + ": ";
        String asker = "a-" + cli.kind(), other = "b-" + cli.kind();
        post(chat("project1", asker), "{}");
        post(chat("project1", other), "{}");
        for (String call : List.of("create_chat {\"provider\":\"" + cli.kind() + "\"}",
                "set_chat_provider {\"chatId\":\"" + other + "\",\"provider\":\"" + cli.kind() + "\"}")) {
            String tool = call.substring(0, call.indexOf(' '));
            say("project1", asker, "RUN " + call);
            String expected = tool.equals("create_chat") ? "error: create_chat failed: " + cli.text() : "error: " + cli.text();
            boolean told = within(15, () -> ASKED.stream().anyMatch(m -> m.startsWith(expected)));
            check(told, "3" + s + tool + " answers with the text", "results: " + ASKED.stream().filter(m -> m.startsWith("ok")
                    || m.startsWith("error") || m.startsWith("created")).toList());
            within(10, () -> get(chat("project1", asker) + "/status").contains("\"busy\":false"));
        }
        check(provider("project1", other).equals("openai-compat"), "3" + s + "the other conversation stays on Local LLM",
                provider("project1", other));
        say("project1", asker, "RUN ask_chat {\"chatId\":\"k-" + cli.kind() + "\",\"prompt\":\"Reply READY\"}");
        String failed = "its turn failed: " + cli.text();
        boolean told = within(30, () -> ASKED.stream().anyMatch(m -> m.contains(failed)));
        check(told, "4" + s + "a conversation that asked the one whose CLI is gone is told the text",
                "asked: " + ASKED.stream().filter(m -> m.contains("k-" + cli.kind())).toList());
    }

    public static void main(String[] args) throws Exception {
        port = Integer.parseInt(args[0]);
        jars = Path.of(args[1]).toAbsolutePath();
        run = Files.createDirectories(jars.resolve("run-" + System.currentTimeMillis()));
        Files.createDirectories(run.resolve("work"));
        String without = System.getProperty("path-without", "/usr/bin:/bin");
        try {
            serveModel();
            start(System.getenv("PATH"));
            post("/api/projects", "{}");
            post("/api/projects", "{}");
            both(MissingCliCheck::prepare);
            stop();

            start(without);
            String before = get("/api/projects/project1/chats");
            both(MissingCliCheck::fromConversations);
            JsonNode after = JSON.readTree(get("/api/projects/project1/chats"));
            check(after.size() == JSON.readTree(before).size() + 4, "3 create_chat made no conversation", before + " -> " + after);
            both(MissingCliCheck::onScreen);
            stop();

            start(System.getenv("PATH"));
            both(cli -> {
                String answer = ask(cli, "k-" + cli.kind());
                check(answer.contains("READY\""), "6 " + cli.kind() + ": with the CLI back the conversation answers", answer);
            });
        } catch (Throwable e) {
            e.printStackTrace(System.out);
            FAILURES.incrementAndGet();
        } finally {
            stop();
        }
        System.out.println(FAILURES.get() == 0 ? "ALL PASSED" : FAILURES.get() + " FAILED");
        System.exit(FAILURES.get() == 0 ? 0 : 1);
    }
}
