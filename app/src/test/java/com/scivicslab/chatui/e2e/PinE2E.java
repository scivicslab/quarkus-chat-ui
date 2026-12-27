package com.scivicslab.chatui.e2e;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * E2E: pinning a question and its answer to the right pane ({@code PinnedBubbles_261227_oo01}).
 *
 * <p>A {@code main()} program against an already-running instance; it neither starts nor stops one. The instance
 * takes its model from the stand-in LLM server this program opens, so start it with an empty database and
 * {@code -Dquarkus.http.port=28092 -Dchat-ui.servers=http://localhost:28093}. Run the phase {@code first}, restart
 * the instance, then run the phase {@code after-restart}:</p>
 * <pre>
 *   java ... com.scivicslab.chatui.e2e.PinE2E first
 *   java ... com.scivicslab.chatui.e2e.PinE2E after-restart
 * </pre>
 */
public class PinE2E {

    private static final String BASE_URL =
            System.getenv().getOrDefault("CHAT_UI_URL", "http://localhost:28092/");
    private static final int LLM_PORT = Integer.parseInt(System.getenv().getOrDefault("STUB_LLM_PORT", "28093"));
    private static final String QUESTION = "Please write the plan";
    /** Longer than the screen, so the right pane has something to scroll. */
    private static final String ANSWER = "## Plan\n\n1. copy the settings\n2. add a test"
            + IntStream.rangeClosed(1, 80).mapToObj(i -> "\n\nDetail line " + i).collect(Collectors.joining());
    private static final String SHOTS_DIR = System.getenv().getOrDefault("SHOTS_DIR", "target");

    private static final String BOXES = "#chat-area .message[data-turn-id] > .pin-check input";
    private static final String CARDS = "#pinned-list .pin-card";

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws IOException {
        boolean afterRestart = args.length > 0 && args[0].equals("after-restart");
        HttpServer llm = standInLlm();
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true));
            Page page = browser.newPage();
            page.setViewportSize(1600, 900);
            page.setDefaultTimeout(20_000);
            page.navigate(BASE_URL);
            page.waitForSelector("#prompt-input");
            if (afterRestart) afterRestart(page);
            else first(page);
            browser.close();
        } catch (RuntimeException e) {
            check("the run finished: " + e.getMessage(), false);
        } finally {
            llm.stop(0);
        }
        System.out.printf("%nResults: %d passed, %d failed%n", passed, failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    private static void first(Page page) {
        page.fill("#prompt-input", QUESTION);
        page.click("#send-btn");
        page.waitForFunction("() => document.querySelectorAll('" + BOXES + ":not(:disabled)').length === 2");
        check("both new bubbles can be pinned", true);

        page.locator(BOXES).nth(1).check();
        page.locator(BOXES).nth(0).check();
        page.waitForFunction("() => document.querySelectorAll('" + CARDS + "').length === 2");
        check("ticking switches the right pane to Pinned", page.isVisible("#pinned-list"));
        check("the question comes first", "question".equals(page.locator(CARDS).nth(0).getAttribute("data-role")));
        check("the answer is shown in full, formatted",
                page.locator(CARDS + " .pin-body h2").count() == 1
                        && page.locator(CARDS + " .pin-body li").count() == 2);
        check("the menu entry carries the count",
                "Pinned (2)".equals(page.locator("#right-tab-select option[value=pinned]").textContent()));
        page.locator(CARDS).nth(1).locator(".pin-goto").click();
        check("Go to marks the bubble", page.locator("#chat-area .pin-target").count() == 1);
        shot(page, "pin-1-ticked.png");

        headingCollapses(page);
        pinStaysStillWhileTalking(page);
        eachConversationHasItsOwnPins(page);

        page.reload();
        page.waitForFunction("() => document.querySelectorAll('" + BOXES + ":checked').length === 2");
        check("after a reload both boxes are ticked", true);
    }

    private static void headingCollapses(Page page) {
        page.locator(CARDS).nth(1).locator(".pin-title").click();
        check("clicking the heading folds the card", !page.locator(CARDS).nth(1).locator(".pin-body").isVisible());
        shot(page, "pin-2-folded.png");
        page.locator(CARDS).nth(1).locator(".pin-title").click();
        check("clicking it again unfolds", page.locator(CARDS).nth(1).locator(".pin-body").isVisible());
    }

    private static void pinStaysStillWhileTalking(Page page) {
        check("the pinned text is longer than the pane", (Boolean) page.evaluate(
                "() => { const l = document.querySelector('#pinned-list'); return l.scrollHeight > l.clientHeight + 300; }"));
        page.evaluate("() => { document.querySelector('#pinned-list').scrollTop = 300; }");
        Object top = page.evaluate("() => document.querySelector('#pinned-list').scrollTop");
        String content = page.locator("#pinned-list").innerHTML();
        shot(page, "pin-3-before-talking.png");
        for (int turn = 2; turn <= 4; turn++) {
            ask(page, "Follow-up question " + turn, turn * 2);
        }
        Object topAfter = page.evaluate("() => document.querySelector('#pinned-list').scrollTop");
        check("after 3 more turns the pane is at the same scroll position (" + top + " -> " + topAfter + ")",
                ((Number) top).intValue() == 300 && top.equals(topAfter));
        check("after 3 more turns the pane shows the same content",
                content.equals(page.locator("#pinned-list").innerHTML()));
        shot(page, "pin-4-after-talking.png");
    }

    private static void eachConversationHasItsOwnPins(Page page) {
        String content = page.locator("#pinned-list").innerHTML();
        String project = (String) page.evaluate("() => window.chatUiGetActiveChat().projectId");
        String first = (String) page.evaluate("() => window.chatUiGetActiveChat().chatId");
        String other = (String) page.evaluate("p => fetch('api/projects/' + p + '/chats', {method: 'POST'})"
                + ".then(r => r.json()).then(b => b.chatId)", project);

        switchTo(page, project, other);
        page.waitForFunction("() => document.querySelectorAll('" + CARDS + "').length === 0"
                + " && document.querySelectorAll('#chat-area .message[data-turn-id]').length === 0");
        check("another conversation does not show these pins", true);
        ask(page, "A question in the other conversation", 2);
        page.locator(BOXES).nth(0).check();
        page.waitForFunction("() => document.querySelectorAll('" + CARDS + "').length === 1");
        check("the other conversation shows its own pin", page.locator(CARDS + " .pin-body").textContent()
                .contains("A question in the other conversation"));
        shot(page, "pin-5-other-conversation.png");

        switchTo(page, project, first);
        page.waitForFunction("() => document.querySelectorAll('" + CARDS + "').length === 2");
        check("switching back shows the first pins again",
                content.equals(page.locator("#pinned-list").innerHTML()));
        shot(page, "pin-6-switched-back.png");
    }

    private static void switchTo(Page page, String project, String chat) {
        page.evaluate("a => window.chatUiSwitchChat(a[0], a[1])", List.of(project, chat));
    }

    /** Sends a prompt and waits until the conversation has {@code bubbles} bubbles that can be pinned. */
    private static void ask(Page page, String question, int bubbles) {
        page.fill("#prompt-input", question);
        page.click("#send-btn");
        page.waitForFunction("() => document.querySelectorAll('" + BOXES + ":not(:disabled)').length === " + bubbles);
    }

    private static void shot(Page page, String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(Paths.get(SHOTS_DIR, name)));
    }

    private static void afterRestart(Page page) {
        page.waitForFunction("() => document.querySelectorAll('" + BOXES + ":checked').length === 2");
        check("after a restart both restored bubbles are ticked", true);
        page.selectOption("#right-tab-select", "pinned");
        check("Go to works on a restored bubble", page.locator(CARDS + " .pin-goto").nth(1).isEnabled());
        shot(page, "pin-7-after-restart.png");

        page.locator(CARDS).nth(1).locator(".pin-unpin").click();
        page.waitForFunction("() => document.querySelectorAll('" + BOXES + ":checked').length === 1");
        check("Unpin unticks the bubble", page.locator(CARDS).count() == 1);
        page.locator(BOXES).nth(1).check();
        page.waitForFunction("() => document.querySelectorAll('" + CARDS + "').length === 2");
        page.locator(BOXES).nth(1).uncheck();
        page.waitForFunction("() => document.querySelectorAll('" + CARDS + "').length === 1");
        check("unticking removes the card", true);

        page.click("#clear-chat-btn");
        page.waitForFunction("() => document.querySelectorAll('#chat-area .message[data-turn-id]').length === 0");
        check("after /clear the pin stays", page.locator(CARDS).count() == 1);
        check("after /clear Go to cannot be pressed", page.locator(CARDS + " .pin-goto").isDisabled());
        shot(page, "pin-8-after-clear.png");
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (ok) passed++;
        else failed++;
    }

    /** An OpenAI-compatible server that answers every request with the same text. */
    private static HttpServer standInLlm() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", LLM_PORT), 0);
        server.createContext("/", exchange -> {
            boolean chat = exchange.getRequestURI().getPath().endsWith("/chat/completions");
            String body = chat
                    ? "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\""
                            + ANSWER.replace("\n", "\\n") + "\"},\"finish_reason\":null}]}\n\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                            + "data: [DONE]\n\n"
                    : "{\"data\":[{\"id\":\"stand-in\",\"max_model_len\":100000}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", chat ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return server;
    }
}
