import com.microsoft.playwright.*;
import com.microsoft.playwright.options.LoadState;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Browser check of the Suggest prompt view of the right pane (SuggestPromptGuidedByWorkFrame_261128_oo01), the three
 * screens: topics, numbered steps, prompt candidates. There is no button beside Send and no dialog. Two conversations:
 * chat-01 is the superior of chat-02; chat-03 is a conversation whose first update learns nothing. Run against a throwaway
 * instance that talks to e2e/ScriptedModelServer.java. Java Playwright, outside the Maven build.
 *
 * <ol>
 * <li>The menu has "Suggest prompt"; the old button and dialog are gone; the two entry buttons are not shown.</li>
 * <li>One "Analyze conversation" turns the body into the topic list with no further action; open topics come first.</li>
 * <li>A topic row leads to its steps, numbered 1., 2., ...; no LLM is called; "Back to the topics" returns.</li>
 * <li>A step row writes the prompt candidates, with exactly one LLM call; "Put in box" fills the input box and sends
 * nothing; "Back to the steps" returns.</li>
 * <li>An update that is running when the person leaves the view shows its progress when they come back, also after a page
 * reload, and ends with "Analyzed. D turns read in all; K still unread." No request is made while another view is shown.</li>
 * <li>An update that ends while the person looks at the steps does not take the screen away.</li>
 * <li>The view follows the conversation shown in the centre pane.</li>
 * <li>Content taller than the pane scrolls inside the view: with a short window, twelve long instructions, twelve topics
 * and twelve steps make {@code #suggest-body} scroll, the buttons above it stay in place, the page does not scroll, and the
 * last "Put in box" can be reached and pressed, in the last-message list and in every stage of the big picture.</li>
 * <li>A frame with no topic, whose mark has moved, is read again from the first turn by the button.</li>
 * </ol>
 *
 * <pre>
 * java -cp ~/works/w206-e2e-test/target/w206-e2e-test-1.0.0-shaded.jar e2e/ScriptedModelServer.java 28978 &amp;
 * java -cp ~/works/w206-e2e-test/target/w206-e2e-test-1.0.0-shaded.jar e2e/SuggestFrameCheck.java http://localhost:28979 [shotDir]
 * </pre>
 *
 * Exits 0 when every check passes, and writes screenshots to the directory (default /tmp/uitest/).
 */
public class SuggestFrameCheck {

    static String base = "http://localhost:28979";
    static Path shots = Path.of("/tmp/uitest");
    static final HttpClient http = HttpClient.newHttpClient();
    static int failures = 0;

    static String rest(String method, String path, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json");
        b = json == null ? b.method(method, HttpRequest.BodyPublishers.noBody())
                : b.method(method, HttpRequest.BodyPublishers.ofString(json));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
        if (!ok) failures++;
    }

    static void waitIdle(String chat) throws Exception {
        Thread.sleep(800);
        for (int i = 0; i < 120; i++) {
            if (rest("GET", "/api/projects/project1/chats/" + chat + "/status", null).contains("\"busy\":false")) return;
            Thread.sleep(500);
        }
    }

    static Page open(BrowserContext ctx, String chat, List<String> errors, List<String> sent) {
        ctx.addInitScript("localStorage.setItem('chat-ui-last-project','project1');"
                + "localStorage.setItem('chat-ui-last-chat','" + chat + "');");
        Page page = ctx.newPage();
        page.onPageError(e -> errors.add(String.valueOf(e)));
        page.onConsoleMessage(m -> {
            if ("error".equals(m.type()) && !m.text().startsWith("Failed to load resource")) errors.add("console: " + m.text());
        });
        page.onRequest(r -> { if (r.method().equals("POST") && r.url().endsWith("/chat")) sent.add(r.postData()); });
        page.navigate(base + "/");
        page.waitForLoadState(LoadState.DOMCONTENTLOADED);
        page.waitForSelector("#actors-tree .actor-name");
        page.waitForFunction("() => document.querySelectorAll('#model-select option').length > 0");
        return page;
    }

    static void shot(Page page, String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(shots.resolve(name)));
    }

    static void pane(Page page, String entry) {
        page.selectOption("#right-tab-select", entry);
        page.waitForSelector("#tab-" + entry + ".active");
    }

    static String status(Page page) {
        return page.textContent("#suggest-analyze-status").strip();
    }

    static void waitStatus(Page page, String startsWith, int ms) {
        page.waitForFunction("p => document.getElementById('suggest-analyze-status').textContent.startsWith(p)", startsWith,
                new Page.WaitForFunctionOptions().setTimeout(ms));
    }

    /** The state of the view's scroll: whether the body scrolls, whether the part above it stays, whether the page stays. */
    @SuppressWarnings("unchecked")
    static void scrollCheck(Page page, String what, String lastSelector, String shotName) {
        page.waitForSelector(lastSelector);
        String headTop = "() => ['suggest-analyze-btn','suggest-nav'].map(i => Math.round(document.getElementById(i).getBoundingClientRect().top)).join(',')";
        Object before = page.evaluate(headTop);
        Object[] m = ((java.util.List<Object>) page.evaluate("() => { const b = document.getElementById('suggest-body');"
                + " return [b.scrollHeight, b.clientHeight, getComputedStyle(b).overflowY]; }")).toArray();
        long sh = ((Number) m[0]).longValue(), ch = ((Number) m[1]).longValue();
        check(sh > ch, what + ": the body is taller than its box and scrolls (scrollHeight " + sh + " > clientHeight " + ch + ", overflow-y " + m[2] + ")");
        long top = ((Number) page.evaluate("() => { const b = document.getElementById('suggest-body'); b.scrollTop = b.scrollHeight;"
                + " return Math.round(b.scrollTop); }")).longValue();
        check(top > 0 && top >= sh - ch - 2, what + ": scrollTop moves to the bottom (" + top + " of " + (sh - ch) + ")");
        check(before.equals(page.evaluate(headTop)), what + ": the buttons above the body stay in place while it scrolls: " + before);
        check(((Number) page.evaluate("() => Math.round(document.scrollingElement.scrollTop)")).intValue() == 0,
                what + ": the page itself does not scroll");
        // The last button is inside the body's box, and the element at its centre is the button itself.
        Object inView = page.evaluate("sel => { const els = document.querySelectorAll(sel); const e = els[els.length - 1];"
                + " const r = e.getBoundingClientRect(), b = document.getElementById('suggest-body').getBoundingClientRect();"
                + " const at = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);"
                + " return r.top >= b.top - 1 && r.bottom <= b.bottom + 1 && (at === e || e.contains(at)); }", lastSelector);
        check(Boolean.TRUE.equals(inView), what + ": the last button is inside the body's box and nothing covers it");
        shot(page, shotName);
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        if (args.length > 0) base = args[0];
        if (args.length > 1) shots = Path.of(args[1]);
        Files.createDirectories(shots);
        // chat-02 is chat-01's subordinate; both have one finished turn, and nothing has analyzed them yet.
        rest("POST", "/api/projects/project1/chats/02?under=01", null);
        List<String> errors = new ArrayList<>();
        try (Playwright pw = Playwright.create()) {
            Browser browser = pw.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true));

            // ---- the subordinate: an empty work frame ----
            List<String> sent2 = new ArrayList<>();
            BrowserContext ctx2 = browser.newContext(new Browser.NewContextOptions().setViewportSize(1400, 900));
            Page sub = open(ctx2, "02", errors, sent2);
            check(sub.locator("#right-tab-select option[value=suggest]").count() == 1
                    && sub.textContent("#right-tab-select option[value=suggest]").strip().equals("Suggest prompt"),
                    "1. the right-pane menu has the entry Suggest prompt");
            check(sub.locator("#suggest-btn").count() == 0 && sub.locator("#suggest-overlay").count() == 0
                    && sub.locator("#suggest-dialog").count() == 0, "1. no button and no dialog are left in the page");
            sub.fill("#prompt-input", "ASK-OPEN anything left?");
            sub.click("#send-btn");
            waitIdle("02");
            int[] llmCalls = {0};
            sub.onRequest(r -> { if (r.method().equals("POST") && r.url().contains("/suggest-")
                    && !r.url().endsWith("/suggest-frame/analyze")) llmCalls[0]++; });
            pane(sub, "suggest");
            Thread.sleep(1500);
            check(llmCalls[0] == 0, "2. opening the view calls no LLM");
            check(!sub.isVisible("#suggest-last-btn") && !sub.isVisible("#suggest-picture-btn"),
                    "1. the buttons Suggest for the last message and Show the big picture are not shown");
            check(sub.textContent("#suggest-body").contains("No work frame has been recorded yet."),
                    "the body says no work frame is recorded: " + sub.textContent("#suggest-body"));
            check(!sub.isVisible("#suggest-back-btn"), "no Back button on the topics screen");
            shot(sub, "1-subordinate-no-work-frame.png");

            // ---- the superior ----
            List<String> sent1 = new ArrayList<>();
            BrowserContext ctx1 = browser.newContext(new Browser.NewContextOptions().setViewportSize(1400, 900));
            Page sup = open(ctx1, "01", errors, sent1);
            sup.fill("#prompt-input", "ASK-OPEN anything left?");
            sup.click("#send-btn");
            waitIdle("01");
            pane(sup, "suggest");
            int[] calls = {0, 0, 0};   // POST suggest-followups, POST suggest-question, anything else under suggest-frame/questions
            sup.onRequest(r -> {
                if (!r.method().equals("POST")) return;
                if (r.url().endsWith("/suggest-followups")) calls[0]++;
                else if (r.url().endsWith("/suggest-question")) calls[1]++;
                else if (r.url().endsWith("/suggest-frame/questions")) calls[2]++;
            });
            check(sup.textContent("#suggest-frame-line").contains("No work frame has been recorded"),
                    "the frame line says none is recorded: " + sup.textContent("#suggest-frame-line"));
            sup.click("#suggest-analyze-btn");
            // 2. no further action: the body turns into the topic list by itself
            sup.waitForSelector("#suggest-body .pp-topic-row", new Page.WaitForSelectorOptions().setTimeout(60000));
            waitStatus(sup, "Analyzed", 60000);
            check(status(sup).contains("Analyzed"), "Analyze conversation updated the work frame: " + status(sup));
            List<String> topics = (List<String>) sup.evaluate(
                    "() => Array.from(document.querySelectorAll('#suggest-body .pp-topic-row')).map(b => b.textContent)");
            check(topics.size() == 2, "2. the topic list shows by itself after one press: " + topics);
            check(sup.textContent("#suggest-body .pp-overview").contains("Rebuilding the connector"),
                    "2. the overview leads the list");
            check(sup.textContent("#suggest-body").contains("Topics of this session"), "2. the list has its heading");
            String withSteps = topics.stream().filter(t -> t.contains("Rebuild the connector")).findFirst().orElse("");
            check(withSteps.contains("implement") && withSteps.contains("open") && withSteps.contains("1 of 2 steps done"),
                    "2. a row shows the work type, the status and the steps done: " + withSteps);
            check(topics.get(0).contains("Write the design note"), "2. open topics are newest first: " + topics);
            check(!sup.isVisible("#suggest-back-btn"), "2. no Back button on the topics screen");
            shot(sup, "2-superior-topics.png");

            // 3. a topic row leads to its numbered steps, with no LLM call
            sup.locator("#suggest-body .pp-topic-row", new Page.LocatorOptions().setHasText("Rebuild the connector")).click();
            sup.waitForSelector("#suggest-body .pp-step-row");
            check(sup.textContent("#suggest-body .pp-heading").contains("Work steps of \"Rebuild the connector\""),
                    "3. the heading names the topic: " + sup.textContent("#suggest-body .pp-heading"));
            List<String> stepRows = (List<String>) sup.evaluate(
                    "() => Array.from(document.querySelectorAll('#suggest-body .pp-step-line')).map(b => b.textContent)");
            check(stepRows.size() == 2 && stepRows.get(0).startsWith("1. Write the plain POJO") && stepRows.get(0).contains("[done]")
                    && stepRows.get(1).startsWith("2. Wire it into the actor tree") && stepRows.get(1).contains("[in-progress]"),
                    "3. the steps are numbered in order with their progress: " + stepRows);
            check(calls[0] == 0 && calls[1] == 0 && calls[2] == 0, "3. the steps screen calls no LLM and asks for no questions");
            check(sup.isVisible("#suggest-back-btn") && sup.textContent("#suggest-back-btn").strip().equals("Back to the topics"),
                    "3. the Back button says Back to the topics");
            shot(sup, "3-superior-steps.png");
            sup.click("#suggest-back-btn");
            sup.waitForSelector("#suggest-body .pp-topic-row");
            check(sup.locator("#suggest-body .pp-topic-row").count() == 2 && !sup.isVisible("#suggest-back-btn"),
                    "3. Back to the topics returns to the list");
            sup.locator("#suggest-body .pp-topic-row", new Page.LocatorOptions().setHasText("Write the design note")).click();
            sup.waitForSelector("#suggest-body .pp-status");
            check(sup.textContent("#suggest-body").contains("No work steps have been recorded for this topic yet.")
                    && sup.locator("#suggest-body .pp-step-row").count() == 0,
                    "3. a topic with no steps says so and has no row to press");
            sup.click("#suggest-back-btn");
            sup.waitForSelector("#suggest-body .pp-topic-row");

            // 4. a step row writes the candidates: exactly one LLM call
            sup.locator("#suggest-body .pp-topic-row", new Page.LocatorOptions().setHasText("Rebuild the connector")).click();
            sup.waitForSelector("#suggest-body .pp-step-row");
            int sentBefore = sent1.size();
            sup.locator("#suggest-body .pp-step-row").nth(1).click();
            sup.waitForSelector("#suggest-body .pp-text");
            check(calls[0] == 1 && calls[1] == 0 && calls[2] == 0,
                    "4. one LLM call happened, on the step click: followups=" + calls[0] + " question=" + calls[1] + " questions=" + calls[2]);
            String pre = sup.textContent("#suggest-body .pp-preamble");
            check(pre.contains("So far we have been working on:") && pre.contains("Rebuild the connector"),
                    "4. the preamble shows the work frame: " + pre.replace('\n', '|'));
            check(sup.locator("#suggest-body .pp-text").count() >= 3, "4. long instructions are listed");
            check(sup.locator("#suggest-body .pp-use").count() == sup.locator("#suggest-body .pp-text").count(),
                    "4. each instruction has its own Put in box");
            check(sup.textContent("#suggest-back-btn").strip().equals("Back to the steps"), "4. the Back button says Back to the steps");
            shot(sup, "4-superior-candidates.png");
            sup.fill("#prompt-input", "TYPED-BEFORE");
            sup.locator("#suggest-body .pp-use").nth(1).click();
            check(sup.isVisible("#tab-suggest") && sup.locator("#suggest-body .pp-mark").nth(1).textContent().contains("Put in the input box"),
                    "4. Put in box leaves the view open and marks the instruction");
            String got = sup.inputValue("#prompt-input");
            check(got.startsWith("So far we have been working on:") && got.contains("PREDICT-TWO") && !got.contains("TYPED-BEFORE"),
                    "4. the input box holds the preamble and the chosen instruction: " + got.replace('\n', '|'));
            Thread.sleep(800);
            check(sent1.size() == sentBefore, "4. nothing was sent by Put in box");
            sup.click("#suggest-back-btn");
            sup.waitForSelector("#suggest-body .pp-step-row");
            check(calls[0] == 1 && sup.textContent("#suggest-body .pp-heading").contains("Work steps of"),
                    "4. Back to the steps returns to the steps with no new LLM call");
            sup.click("#suggest-back-btn");
            sup.waitForSelector("#suggest-body .pp-topic-row");

            // Nothing new to analyze a second time.
            sup.click("#suggest-analyze-btn");
            sup.waitForFunction("() => document.getElementById('suggest-analyze-status').textContent.startsWith('Nothing')");
            check(status(sup).contains("Nothing new to analyze"), "a second Analyze finds nothing new: " + status(sup));
            shot(sup, "8-superior-nothing-new.png");

            // An update that is still running when the person leaves the view shows its progress when they return.
            for (int i = 0; i < 2; i++) {
                sup.fill("#prompt-input", "SLOW-ANALYZE ASK-OPEN more " + i + "?");
                sup.click("#send-btn");
                waitIdle("01");
            }
            pane(sup, "tokens");
            pane(sup, "suggest");
            check(!sup.isDisabled("#suggest-analyze-btn") && status(sup).isEmpty(),
                    "5. before the run: the button is enabled and the status is empty");
            sup.click("#suggest-analyze-btn");
            waitStatus(sup, "Analyzing\u2026 0 of 2", 10000);
            check(sup.isDisabled("#suggest-analyze-btn"), "5. while it runs the button is disabled: " + status(sup));
            // The turns read before this update are said apart from the ones it reads (design 340, "Update progress").
            java.util.regex.Matcher before = java.util.regex.Pattern
                    .compile("^Analyzing\u2026 0 of 2 new turns read \\((\\d+) read before\\)$").matcher(status(sup));
            check(before.matches(), "5. the line says how many turns were read before this update: " + status(sup));
            int readBefore = before.matches() ? Integer.parseInt(before.group(1)) : -1;
            shot(sup, "9-superior-analyzing-progress.png");

            pane(sup, "settings");
            check(!sup.isVisible("#tab-suggest"), "5. another view is shown while the update runs on");
            int[] polls = {0};
            sup.onRequest(r -> { if (r.url().endsWith("/suggest-frame")) polls[0]++; });
            Thread.sleep(2500);
            check(polls[0] == 0, "5. no request is made for the view while another view is shown: " + polls[0]);
            pane(sup, "suggest");
            waitStatus(sup, "Analyzing", 5000);
            String back = status(sup);
            check(back.equals("Analyzing\u2026 0 of 2 new turns read (" + readBefore + " read before)")
                    && sup.isDisabled("#suggest-analyze-btn"),
                    "5. back mid-run: the progress shows and the button is disabled: " + back);
            shot(sup, "10-superior-back-mid-run.png");

            // Even a page that never pressed the button (a reload) reads the run from the server.
            sup.reload();
            sup.waitForSelector("#actors-tree .actor-name");
            pane(sup, "suggest");
            waitStatus(sup, "Analyzing", 5000);
            check(sup.isDisabled("#suggest-analyze-btn"), "5. after a page reload the running update shows too: " + status(sup));

            waitStatus(sup, "Analyzed", 40000);
            check(status(sup).equals("Analyzed. " + (readBefore + 2) + " turns read in all; 0 still unread.")
                    && !sup.isDisabled("#suggest-analyze-btn"),
                    "5. when it ends the line says Analyzed and the button is enabled: " + status(sup));
            shot(sup, "11-superior-analyzed-after-run.png");

            // 6. an update that ends while the person looks at the steps does not take the screen away
            // (the scripted model adds its two topics again at every update, so the list holds four by now, and six after this update; its steps always go to
            // topic 1, so the row to open is the one that has steps)
            sup.locator("#suggest-body .pp-topic-row", new Page.LocatorOptions().setHasText("steps done")).first().click();
            sup.waitForSelector("#suggest-body .pp-step-row");
            sup.fill("#prompt-input", "SLOW-ANALYZE ASK-OPEN while I look at the steps?");
            sup.click("#send-btn");
            waitIdle("01");
            sup.click("#suggest-analyze-btn");
            waitStatus(sup, "Analyzing", 10000);
            waitStatus(sup, "Analyzed", 40000);
            check(sup.locator("#suggest-body .pp-step-row").count() >= 1
                    && sup.textContent("#suggest-body .pp-heading").contains("Work steps of")
                    && sup.isVisible("#suggest-back-btn"),
                    "6. the steps screen is still there after the update ended: " + status(sup));
            sup.click("#suggest-back-btn");
            sup.waitForSelector("#suggest-body .pp-topic-row");
            check(sup.locator("#suggest-body .pp-topic-row").count() == 6, "6. going back shows the new topic list, six topics (three updates)");

            // The view follows the conversation shown in the centre pane.
            check(sup.textContent("#suggest-frame-line").contains("Work frame updated"), "6. chat-01 has a work frame");
            sup.locator("#actors-tree .actor-name", new Page.LocatorOptions().setHasText("chat-02")).first().click();
            sup.waitForFunction("() => document.getElementById('suggest-frame-line').textContent.includes('No work frame')",
                    null, new Page.WaitForFunctionOptions().setTimeout(8000));
            check(sup.isVisible("#tab-suggest") && sup.locator("#suggest-body .pp-topic-row").count() == 0
                    && sup.textContent("#suggest-body").contains("No work frame has been recorded yet."),
                    "6. switching to chat-02 shows chat-02's frame and clears the lists");
            shot(sup, "12-view-follows-the-centre-pane.png");


            // ---- 7. content taller than the pane scrolls inside the view ----
            // A third conversation whose reply, work frame and instructions are all long, in a short window.
            rest("POST", "/api/projects/project1/chats/03", null);
            BrowserContext ctx3 = browser.newContext(new Browser.NewContextOptions().setViewportSize(1400, 560));
            Page tall = open(ctx3, "03", errors, new ArrayList<>());
            tall.fill("#prompt-input", "ASK-TALL TALL-FRAME please go on");
            tall.click("#send-btn");
            waitIdle("03");
            pane(tall, "suggest");
            tall.click("#suggest-last-btn");
            scrollCheck(tall, "7. last-message list", "#suggest-body .pp-use", "13-tall-last-message-list-scrolled-to-bottom.png");
            String lastText = tall.locator("#suggest-body .pp-text").last().textContent().strip();
            tall.locator("#suggest-body .pp-use").last().click();
            check(lastText.length() > 40 && tall.inputValue("#prompt-input").contains(lastText),
                    "7. the last \"Put in box\" of the list can be pressed after scrolling: " + tall.inputValue("#prompt-input").substring(0, 40));

            tall.click("#suggest-analyze-btn");
            waitStatus(tall, "Analyzed", 60000);
            tall.waitForFunction("() => !document.getElementById('suggest-picture-btn').disabled");
            tall.click("#suggest-picture-btn");
            scrollCheck(tall, "7. topic stage", "#suggest-body .pp-topic", "14-tall-topic-stage-scrolled-to-bottom.png");
            check(tall.locator("#suggest-body .pp-topic").count() == 12, "7. twelve topics are listed: " + tall.locator("#suggest-body .pp-topic").count());
            tall.locator("#suggest-body .pp-topic").last().click();
            // The last topic has no steps, so the view goes straight to the fixed questions.
            tall.waitForSelector("#suggest-body .pp-fixed");
            check(tall.locator("#suggest-body .pp-fixed").count() >= 1, "7. the last topic can be pressed after scrolling");
            // Back to the first topic, which has twelve steps.
            tall.click("#suggest-picture-btn");
            tall.waitForSelector("#suggest-body .pp-topic");
            tall.locator("#suggest-body .pp-topic").first().click();
            tall.waitForSelector("#suggest-body .pp-step");
            scrollCheck(tall, "7. step stage", "#suggest-body .pp-step", "15-tall-step-stage-scrolled-to-bottom.png");
            tall.locator("#suggest-body .pp-step").last().click();
            tall.waitForSelector("#suggest-body .pp-fixed");
            tall.locator("#suggest-body .pp-fixed").first().click();
            tall.waitForSelector("#suggest-body .pp-preamble");
            scrollCheck(tall, "7. instruction stage", "#suggest-body .pp-use", "16-tall-instruction-stage-scrolled-to-bottom.png");
            String lastInstruction = tall.locator("#suggest-body .pp-text").last().textContent().strip();
            tall.locator("#suggest-body .pp-use").last().click();
            check(tall.inputValue("#prompt-input").contains(lastInstruction) && tall.isVisible("#tab-suggest"),
                    "7. the last \"Put in box\" of the instruction stage fills the input box and the view stays open");

            // 8. a frame with no topic whose mark has moved: the button reads the session again from its first turn
            rest("POST", "/api/projects/project1/chats/03", null);
            Page third = open(browser.newContext(new Browser.NewContextOptions().setViewportSize(1400, 900)), "03", errors, new ArrayList<>());
            third.fill("#prompt-input", "REREAD-ONCE ASK-OPEN anything left?");
            third.click("#send-btn");
            waitIdle("03");
            pane(third, "suggest");
            third.click("#suggest-analyze-btn");
            waitStatus(third, "Analyzed", 40000);
            check(third.locator("#suggest-body .pp-topic-row").count() == 0
                    && third.textContent("#suggest-body").contains("No topics have been recorded for this session yet."),
                    "8. the first update learned nothing: the body says no topics: " + third.textContent("#suggest-body"));
            check(status(third).equals("Analyzed. 1 turn read in all; 0 still unread."), "8. the mark moved: " + status(third));
            third.click("#suggest-analyze-btn");
            third.waitForSelector("#suggest-body .pp-topic-row", new Page.WaitForSelectorOptions().setTimeout(40000));
            check(third.locator("#suggest-body .pp-topic-row").count() == 2,
                    "8. the second press read the first turn again and the topics came: " + status(third));
            shot(third, "17-reread-from-the-first-turn.png");

            check(errors.isEmpty(), "no page error: " + errors);
            browser.close();
        }
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
