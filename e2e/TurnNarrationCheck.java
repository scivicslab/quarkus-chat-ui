import com.microsoft.playwright.*;
import com.microsoft.playwright.options.LoadState;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Browser check of the Narrate turn view of the right pane (TurnNarration_261221_oo01). Explain now asks the Local LLM
 * to say what the conversation's latest turn is doing, from the steps that turn has recorded. A conversation with no
 * turn shows that nothing is recorded yet. While a turn is running, the explanation is made from the steps so far.
 * After the turn ends, a second press is made from more steps. Neither press adds anything to the conversation. Run
 * against a throwaway instance that has chat-01 and talks to e2e/ScriptedModelServer.java (SCENARIO-N). Java
 * Playwright, outside the Maven build.
 *
 * <pre>
 * java -cp ~/works/w206-e2e-test/target/w206-e2e-test-1.0.0-shaded.jar e2e/ScriptedModelServer.java 28978 &amp;
 * java -cp ~/works/w206-e2e-test/target/w206-e2e-test-1.0.0-shaded.jar e2e/TurnNarrationCheck.java http://localhost:28979
 * </pre>
 *
 * Exits 0 when every check passes, and writes screenshots to /tmp/uitest/ (create the directory first).
 */
public class TurnNarrationCheck {

    static String base = "http://localhost:28979";
    static final String CHAT = "/api/projects/project1/chats/01";
    static final HttpClient http = HttpClient.newHttpClient();
    static int failures = 0;

    static String get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
        if (!ok) failures++;
    }

    static boolean busy() throws Exception {
        return get(CHAT + "/status").contains("\"busy\":true");
    }

    /** Presses Explain now and waits for the newest explanation to finish; returns its head and body. */
    static String[] explain(Page page, int itemsBefore) {
        page.click("#narrate-btn");
        page.waitForFunction("n => document.querySelectorAll('#narrate-list .narrate-item').length > n", itemsBefore);
        page.waitForFunction("() => !document.getElementById('narrate-btn').disabled",
                null, new Page.WaitForFunctionOptions().setTimeout(120_000));
        Locator newest = page.locator("#narrate-list .narrate-item").first();
        return new String[] { newest.locator(".narrate-head").textContent(), newest.locator(".narrate-body").textContent() };
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0) base = args[0];
        try (Playwright pw = Playwright.create()) {
            Browser browser = pw.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true));
            BrowserContext ctx = browser.newContext(new Browser.NewContextOptions().setViewportSize(1400, 900));
            ctx.addInitScript("localStorage.setItem('chat-ui-last-project','project1');"
                    + "localStorage.setItem('chat-ui-last-chat','01');");
            Page page = ctx.newPage();
            List<String> errors = new ArrayList<>();
            page.onPageError(e -> errors.add(String.valueOf(e)));
            page.onConsoleMessage(m -> {
                if ("error".equals(m.type()) && !m.text().startsWith("Failed to load resource")) errors.add("console: " + m.text());
            });
            page.navigate(base + "/");
            page.waitForLoadState(LoadState.DOMCONTENTLOADED);
            page.waitForSelector("#actors-tree .actor-name");
            page.waitForFunction("() => document.querySelectorAll('#model-select option').length > 0");

            page.selectOption("#right-tab-select", "narrate");
            page.waitForSelector("#tab-narrate.active");
            check(page.isVisible("#narrate-btn") && !page.isDisabled("#narrate-btn"), "the view shows an enabled Explain now");
            page.waitForFunction("() => document.querySelectorAll('#narrate-lang option').length > 0");
            check(page.locator("#narrate-lang option").count() == 13 && "ja".equals(page.inputValue("#narrate-lang")),
                    "the language list beside Explain now has the 13 Translate languages and starts on Japanese");

            // 1. A conversation with no turn: the view says no step is recorded.
            String[] none = explain(page, 0);
            check(none[1].contains("no step recorded"), "no turn yet: the view says so: " + none[1]);

            // 2. A running turn: three reads are done and the fourth model call is held for 30 s.
            page.fill("#prompt-input", "SCENARIO-N read the three narration files");
            page.click("#send-btn");
            Thread.sleep(6_000);
            check(busy(), "the turn is still running when Explain now is pressed");
            String[] running = explain(page, 1);
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("/tmp/uitest/narrate-1-running.png")));
            check(running[1].contains("NARRATION-OK") && running[1].contains("tools=read"),
                    "the explanation is made from steps that name the read tool: " + running[1]);
            check(running[1].contains("modelSteps=3 toolCalls=3") && running[1].contains(" running"),
                    "it is made from the running turn's steps so far: " + running[1]);
            check(running[0].contains("3 model steps, 3 tool calls") && running[0].contains("turn 1"),
                    "the head gives the turn and the counts: " + running[0]);
            check(busy(), "the turn is still running after the explanation");

            // 3. The turn ends; the explanation is not in the conversation.
            for (int i = 0; i < 120 && busy(); i++) Thread.sleep(500);
            String conversation = get(CHAT + "/conversation");
            check(conversation.contains("N-DONE"), "the turn ended with its own answer");
            check(!conversation.contains("NARRATION-OK"), "the explanation is not in the conversation");

            // 3b. The System Log holds each call with its arguments before its result, and the model's text
            //     without call markup (TurnStepsInSystemLog_261221_oo01).
            String log = get(CHAT + "/log");
            boolean ascending = log.indexOf("turn1/step1/llm start") < log.indexOf("turn1/step2/llm start");
            for (int n = 1; n <= 3; n++) {
                String start = "turn1/step" + n + "/tool start: read {\\\"path\\\":\\\"narration-e2e-" + n + ".txt\\\"}";
                String result = "turn1/step" + n + "/tool result: read";
                int s = log.indexOf(start), r = log.indexOf(result);
                check(s >= 0 && r >= 0 && (ascending ? s < r : s > r),
                        "the System Log shows step " + n + "'s call with its arguments before its result");
            }
            check(log.contains("/llm said: N-DONE"), "the System Log shows the model's final text");
            check(!log.contains("said: <function_calls>") && !log.contains("/tool: read"),
                    "no call markup in a said line, and the old name-only tool line is gone");

            // 4. After the end: a second press is made from more steps, and adds nothing to the conversation.
            String requestBefore = get(CHAT + "/request-messages");
            String[] ended = explain(page, 2);
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("/tmp/uitest/narrate-2-ended.png")));
            // The end-of-turn reminder check is recorded as a tool step of the turn (reminder_decision), as Sessions shows it.
            check(ended[1].contains("tools=read,reminder_decision modelSteps=4 toolCalls=4") && ended[1].contains(" ended")
                    && ended[1].contains("lang=Japanese"),
                    "after the end the explanation is made from more steps and says the turn ended: " + ended[1]);
            check(page.locator("#narrate-list .narrate-item").count() == 3, "the three explanations are listed, newest first");
            check(get(CHAT + "/conversation").equals(conversation), "the conversation is unchanged by the press");
            check(get(CHAT + "/request-messages").equals(requestBefore), "the request messages are unchanged by the press");

            // 5. The language picked beside Explain now is the language the explanation is asked in.
            page.selectOption("#narrate-lang", "en");
            String[] english = explain(page, 3);
            check(english[1].contains("lang=English"), "with English picked the explanation is asked in English: " + english[1]);
            String unknown = http.send(HttpRequest.newBuilder(URI.create(base + CHAT + "/narrate/stream?lang=xx"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()).body();
            check(unknown.contains("UNKNOWN_LANGUAGE") && !unknown.contains("NARRATION-OK"),
                    "an unknown language is refused without asking the model: " + unknown);

            // 6. The list keeps the newest 20 explanations of a conversation (MissingCliError_261229_oo01).
            for (int n = 4; n < 20; n++) explain(page, n);
            page.evaluate("() => { document.querySelector('#narrate-list .narrate-item:nth-last-child(2)').id = 'second-oldest'; }");
            String oldest = page.locator("#narrate-list .narrate-item").last().textContent();
            String secondOldest = page.locator("#narrate-list .narrate-item").nth(18).textContent();
            page.click("#narrate-btn");
            page.waitForFunction("() => !document.getElementById('second-oldest') && !document.getElementById('narrate-btn').disabled",
                    null, new Page.WaitForFunctionOptions().setTimeout(120_000));
            check(page.locator("#narrate-list .narrate-item").count() == 20, "after 21 presses 20 explanations are listed: "
                    + page.locator("#narrate-list .narrate-item").count());
            String last = page.locator("#narrate-list .narrate-item").last().textContent();
            check(last.equals(secondOldest) && !last.equals(oldest), "the oldest one is gone: " + last);

            check(errors.isEmpty(), "no page errors: " + errors);
            browser.close();
        }
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
