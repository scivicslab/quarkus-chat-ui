import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.*;
import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * Check of a project's Default model and Helper model (ProjectDefaultAndHelperModel_261228_oo01): which model each of the
 * five helper jobs really asks, that a slow promise check does not hold back the next queued message, and the two fields
 * of Project Property. This program is the model server: it offers {@code main}, {@code helper-a} and {@code helper-b},
 * notes the model of every call, holds each promise check for 4 seconds, and lets ScriptedModelServer answer. It has no
 * job queue, as an ordinary OpenAI-compatible server has none.
 *
 * <pre>
 * java -cp playwright.jar ScriptedModelServer.java 28978 &amp;
 * java -cp playwright.jar HelperModelCheck.java &lt;port of this server&gt; 28978 &lt;port of the instance&gt; [queue|jobs|screen|auto|workspace]
 * </pre>
 *
 * The instance is started after this program, with {@code -Dchat-ui.servers=http://127.0.0.1:<port of this server>
 * -Dchat-ui.default-model=main} and the harness plugin; {@code auto} expects one with no reachable server and a
 * {@code claude} on its PATH that prints CLAUDE-ANSWER. This program also plays the AI-workspace's Settings for
 * {@code workspace}, which expects {@code -Dchat-ui.workspace-url=http://127.0.0.1:<port of this server>}.
 */
public class HelperModelCheck {

    record Call(long at, String model, String job) {}

    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient http = HttpClient.newHttpClient();
    static final List<Call> calls = new CopyOnWriteArrayList<>();
    static String base;
    /** The translation model on the AI-workspace's Settings screen; {@code null} while the workspace does not answer. */
    static volatile String named = "";
    static int failures = 0;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
        if (!ok) failures++;
    }

    static String rest(String method, String path, String type, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", type);
        return http.send(b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    static JsonNode json(String method, String path, String body) throws Exception {
        return JSON.readTree(rest(method, path, "application/json", body));
    }

    static JsonNode set(String which, String choice) throws Exception {
        return JSON.readTree(rest("POST", "/api/projects/project1/" + which, "text/plain", choice));
    }

    interface Condition { boolean holds() throws Exception; }

    static boolean waitFor(int seconds, Condition c) throws Exception {
        for (int i = 0; i < seconds * 5; i++) {
            if (c.holds()) return true;
            Thread.sleep(200);
        }
        return c.holds();
    }

    static String jobOf(String body) throws Exception {
        JsonNode messages = JSON.readTree(body).get("messages");
        String last = messages.get(messages.size() - 1).get("content").asText();
        if (last.startsWith("Below is the record of an AI agent's current turn")) return "narrate";
        if (last.contains("You keep a work frame")) return "work frame";
        if (last.contains("bookkeeping check")) return "promise check";
        if (last.contains("TRANSLATE-ME")) return "translate";
        return messages.size() == 1 ? "suggest prompt" : "turn";
    }

    static void serve(int port, int scripted) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", ex -> {
            try (ex) {
                String path = ex.getRequestURI().getPath();
                byte[] in = ex.getRequestBody().readAllBytes();
                if (path.endsWith("/models")) {
                    byte[] out = ("{\"object\":\"list\",\"data\":[{\"id\":\"main\"},{\"id\":\"helper-a\"},{\"id\":\"helper-b\"}]}").getBytes();
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, out.length);
                    ex.getResponseBody().write(out);
                    return;
                }
                if (path.equals("/api/settings/translation-model") && named != null) {
                    byte[] out = ("{\"model\":\"" + named + "\"}").getBytes();
                    ex.sendResponseHeaders(200, out.length);
                    ex.getResponseBody().write(out);
                    return;
                }
                if (!path.endsWith("/chat/completions")) {
                    ex.sendResponseHeaders(404, -1);
                    return;
                }
                String body = new String(in, java.nio.charset.StandardCharsets.UTF_8);
                String job = jobOf(body);
                calls.add(new Call(System.currentTimeMillis(), JSON.readTree(body).get("model").asText(), job));
                if (job.equals("promise check")) Thread.sleep(4000);
                var reply = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + scripted + path))
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(in)).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                ex.getResponseHeaders().set("Content-Type", reply.headers().firstValue("Content-Type").orElse("application/json"));
                ex.sendResponseHeaders(reply.statusCode(), 0);
                ex.getResponseBody().write(reply.body());
            } catch (Exception e) {
                System.out.println("model server: " + e);
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    static final String CHAT = "/api/projects/project1/chats/01";

    static long count(String job) {
        return calls.stream().filter(c -> c.job().equals(job)).count();
    }

    /** Two messages lined up: how long after the first one's call does the second one's come. */
    static void queue() throws Exception {
        calls.clear();
        json("POST", CHAT + "/chat", "{\"text\":\"first\"}");
        json("POST", CHAT + "/chat", "{\"text\":\"second\"}");
        waitFor(20, () -> count("turn") >= 2 && count("promise check") >= 2);
        List<Call> turns = calls.stream().filter(c -> c.job().equals("turn")).toList();
        long gap = turns.size() < 2 ? -1 : turns.get(1).at() - turns.get(0).at();
        check(gap >= 0 && gap < 2000, "the queued message starts without waiting for the 4 s promise check: " + gap + " ms");
        waitFor(10, () -> json("GET", CHAT + "/status", null).toString().contains("\"busy\":false"));
        Thread.sleep(4500);   // the last check's own 4 s
    }

    /** Has each of the five helper jobs done once, and checks that every one asked {@code model}. */
    static void fiveJobs(String model) throws Exception {
        calls.clear();
        json("POST", CHAT + "/chat", "{\"text\":\"a message for " + model + "\"}");
        check(waitFor(10, () -> count("promise check") >= 1), "the answer was checked for a promise");
        JsonNode t = json("POST", CHAT + "/translate", "{\"text\":\"TRANSLATE-ME\",\"language\":\"ja\"}");
        check(t.path("model").asText().equals(model), "translate says which model it used: " + t);
        String narrated = rest("GET", CHAT + "/narrate/stream?lang=en", "text/plain", null);
        if (count("narrate") == 0) narrated = rest("POST", CHAT + "/narrate/stream?lang=en", "application/json", "{}");
        check(narrated.contains("NARRATION-OK"), "narrate answered: " + tail(narrated));
        JsonNode q = json("POST", CHAT + "/suggest-question", "{}");
        check(count("suggest prompt") >= 1, "suggest prompt asked: " + tail(q.toString()));
        JsonNode a = json("POST", CHAT + "/suggest-frame/analyze", "{}");
        check(waitFor(15, () -> count("work frame") >= 1), "the work frame was updated: " + a);
        Set<String> asked = new TreeSet<>();
        for (Call c : calls) if (!c.job().equals("turn")) asked.add(c.job() + "=" + c.model());
        check(asked.equals(new TreeSet<>(List.of("narrate=" + model, "promise check=" + model, "suggest prompt=" + model,
                "translate=" + model, "work frame=" + model))), "every helper job asked " + model + ": " + asked);
        check(calls.stream().filter(c -> c.job().equals("turn")).allMatch(c -> c.model().equals("main")),
                "the conversation itself stayed on main");
        Thread.sleep(4500);
    }

    static void jobs() throws Exception {
        for (String model : List.of("helper-a", "helper-b")) {
            JsonNode saved = set("helper-model", "openai-compat/" + model);
            check(saved.get("type").asText().equals("ok"), saved.toString());
            fiveJobs(model);
        }
        check(waitFor(5, () -> json("GET", CHAT + "/status", null) != null), "the instance still answers");
        JsonNode wrong = set("helper-model", "openai-compat/none");
        check(wrong.get("type").asText().equals("error"), "a model that is not there is refused: " + wrong);
    }

    static String translatedBy() throws Exception {
        return json("POST", CHAT + "/translate", "{\"text\":\"TRANSLATE-ME\",\"language\":\"ja\"}").path("model").asText();
    }

    /** Auto follows the AI-workspace's Settings while the instance runs; a project's own choice does not move. */
    static void workspace() throws Exception {
        set("helper-model", "");
        for (String model : List.of("helper-a", "helper-b")) {
            named = model;
            Thread.sleep(5500);   // one reading of the setting is used for 5 s
            String auto = json("GET", "/api/projects/project1/models", null).path("helperAuto").asText();
            check(auto.equals("Local LLM: " + model), "Settings name " + model + ", Auto shows: " + auto);
            fiveJobs(model);
        }
        set("helper-model", "openai-compat/helper-a");
        check(translatedBy().equals("helper-a"), "the project's own choice comes before the Settings");
        set("helper-model", "");
        named = null;
        Thread.sleep(5500);
        check(translatedBy().equals("helper-b"), "the last value stays while the workspace does not answer");
        named = "not-offered";
        Thread.sleep(5500);
        check(translatedBy().equals("main"), "a model no server offers leaves Auto as it was");
        named = "";
        Thread.sleep(5500);
        check(translatedBy().equals("main"), "a blank setting leaves Auto as it was");
    }

    static String tail(String s) {
        return s.substring(Math.max(0, s.length() - 160)).replaceAll("\\s+", " ");
    }

    static void screen() throws Exception {
        set("default-model", "");
        set("helper-model", "");
        String shots = System.getProperty("shots", "/tmp/uitest");
        try (Playwright pw = Playwright.create()) {
            for (BrowserType type : List.of(pw.chromium(), pw.webkit())) try (Browser browser = type.launch()) {
                for (int[] size : new int[][] {{375, 740}, {820, 1180}, {1400, 900}}) {
                    String where = type.name() + " " + size[0] + ": ";
                    set("helper-model", "");
                    BrowserContext ctx = browser.newContext(new Browser.NewContextOptions().setViewportSize(size[0], size[1]));
                    ctx.addInitScript("localStorage.setItem('chat-ui-last-project','project1');"
                            + "localStorage.setItem('chat-ui-perspective','project');"
                            + "localStorage.setItem('chat-ui-perspective-project','project1');");
                    Page page = ctx.newPage();
                    page.navigate(base + "/");
                    String helper = "#projectprop-helper-model", byDefault = "#projectprop-default-model";
                    page.waitForFunction("() => { const s = document.querySelector('" + helper + "'); return s && !s.disabled && s.options.length > 3; }");
                    if (!page.isVisible(helper)) page.evaluate("() => { const s = document.getElementById('right-tab-select');"
                            + " const o = Array.from(s.options).find(o => o.textContent.includes('Project Property')); s.value = o.value;"
                            + " s.dispatchEvent(new Event('change')); }");
                    if (!page.isVisible(helper)) {
                        for (ElementHandle b : page.querySelectorAll("nav button, #app-tabs button, [data-pane]")) {
                            if (page.isVisible(helper)) break;
                            if (b.isVisible()) b.click();
                        }
                    }
                    page.waitForFunction("() => { const s = document.querySelector('" + helper + "'); return !s.disabled && s.options.length > 3; }");
                    page.locator(helper).scrollIntoViewIfNeeded();
                    check(page.isVisible(helper), where + "the field is shown");
                    String fits = (String) page.evaluate("() => { const out = []; for (const id of ['projectprop-default-model','projectprop-helper-model']) {"
                            + " const r = document.getElementById(id).getBoundingClientRect(), p = document.getElementById('tab-projectprop').getBoundingClientRect();"
                            + " if (r.left < p.left || r.right > p.right + 0.5 || r.right > innerWidth || r.width < 100) out.push(id + ' ' + r.left + '-' + r.right + ' in ' + p.left + '-' + p.right); }"
                            + " return out.join('; '); }");
                    check(fits.isEmpty(), where + "both lists fit the pane " + fits);
                    String auto = page.locator(helper + " option").first().textContent();
                    check(auto.equals("Auto (now: Local LLM: main)"), where + auto);
                    check(page.locator(helper + " option").allTextContents().contains("Claude Code: haiku")
                            || page.locator(helper + " option").allTextContents().stream().anyMatch(s -> s.startsWith("Claude Code") && s.contains("aiku")),
                            where + "offers " + page.locator(helper + " option").allTextContents());
                    page.selectOption(helper, "openai-compat/helper-b");
                    page.waitForFunction("() => document.getElementById('projectprop-helper-model-outcome').textContent.startsWith('ok:')");
                    page.screenshot(new Page.ScreenshotOptions().setPath(java.nio.file.Path.of(shots, "helper-" + type.name() + "-" + size[0] + ".png")));
                    page.reload();
                    page.waitForFunction("() => document.querySelector('" + helper + "').value === 'openai-compat/helper-b'");
                    check("".equals(page.inputValue(byDefault)), where + "the choice is there after a reload, the other one untouched");
                    ctx.close();
                }
            }
        }
        set("default-model", "openai-compat/helper-a");
        String made = json("POST", "/api/projects/project1/chats", null).path("chatId").asText();
        String status = rest("GET", "/api/projects/project1/chats/" + made + "/status", "application/json", null);
        check(status.contains("helper-a"), "a new conversation starts on the Default model: " + tail(status));
    }

    static void auto() throws Exception {
        JsonNode m = json("GET", "/api/projects/project1/models", null);
        check(m.path("helperAuto").asText().equals("Claude Code: haiku"), "Auto without a local model: " + m.path("helperAuto"));
        JsonNode t = json("POST", CHAT + "/translate", "{\"text\":\"TRANSLATE-ME\",\"language\":\"ja\"}");
        check(t.path("translation").asText().equals("CLAUDE-ANSWER") && t.path("model").asText().equals("haiku"), "translated by haiku: " + t);
        check(set("helper-model", "claude/sonnet").path("type").asText().equals("ok"), "Sonnet can be chosen");
        check(json("POST", CHAT + "/translate", "{\"text\":\"x\",\"language\":\"ja\"}").path("model").asText().equals("sonnet"), "and is then asked");
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Throwable e) {   // the model server's thread would keep the program alive
            e.printStackTrace(System.out);
            System.exit(1);
        }
    }

    static void run(String[] args) throws Exception {
        serve(Integer.parseInt(args[0]), Integer.parseInt(args[1]));
        base = "http://127.0.0.1:" + args[2];
        boolean up = waitFor(60, () -> {
            try {
                return !rest("GET", "/api/actors", "application/json", null).isEmpty();
            } catch (java.io.IOException e) {
                return false;
            }
        });
        check(up, "the instance is up");
        for (String part : args[3].split(",")) Map.<String, Part>of("queue", HelperModelCheck::queue, "jobs", HelperModelCheck::jobs,
                "screen", HelperModelCheck::screen, "auto", HelperModelCheck::auto, "workspace", HelperModelCheck::workspace).get(part).run();
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    interface Part { void run() throws Exception; }
}
