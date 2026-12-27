package com.scivicslab.chatui.e2e;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.FrameLocator;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.WaitUntilState;

import java.util.ArrayList;
import java.util.List;

/**
 * E2E: finding something said in a conversation without knowing which conversation
 * ({@code CrossConversationLogSearch_260913_oo01}, {@code ReloadablePanels_261227_oo01}).
 *
 * <p>The path this walks is the one the feature exists for: click {@code outputMultiplexer} in the
 * actor tree, type a phrase, and read the turn it was part of — in a conversation that may have no
 * ConversationSquad on the screen at all, because {@code loader.removeChild} took its actor away and left the
 * log.</p>
 *
 * <p>Per the project's testing standard, this is a {@code main()} program against an
 * already-running instance — it neither starts nor stops one. Point it at an instance whose I/O log
 * holds conversations, and give it a word those conversations contain:</p>
 * <pre>
 *   CHAT_UI_URL=http://localhost:28061/ CHAT_UI_QUERY=actor \
 *     mvn -o test-compile exec:java -Dexec.classpathScope=test \
 *       -Dexec.mainClass=com.scivicslab.chatui.e2e.LogSearchE2E
 * </pre>
 */
public class LogSearchE2E {

    private static final String BASE_URL =
            System.getenv().getOrDefault("CHAT_UI_URL", "http://localhost:28011/");

    /** A word the instance's conversations contain; the search is meant to find it. */
    private static final String QUERY = System.getenv().getOrDefault("CHAT_UI_QUERY", "actor");

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        new LogSearchE2E().run();
        System.out.printf("%nResults: %d passed, %d failed%n", passed, failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    void run() {
        System.out.println("--- LogSearchE2E against " + BASE_URL + " (query: " + QUERY + ") ---");
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch(
                    new BrowserType.LaunchOptions().setHeadless(true));
            try {
                theMultiplexerOpensTheSearchAndAHitOpensItsTurn(browser);
            } finally {
                browser.close();
            }
        }
        if (failed > 0) {
            throw new AssertionError("LogSearchE2E: " + failed + " check(s) failed");
        }
        System.out.println("LogSearchE2E: PASSED");
    }

    private void theMultiplexerOpensTheSearchAndAHitOpensItsTurn(Browser browser) {
        Page page = browser.newPage(new Browser.NewPageOptions().setViewportSize(1600, 900));
        List<String> errors = new ArrayList<>();
        page.onPageError(errors::add);
        page.onConsoleMessage(m -> {
            if ("error".equals(m.type())) {
                errors.add("console: " + m.text());
            }
        });
        try {
            page.navigate(BASE_URL,
                    new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));

            // The multiplexer is the way in: it is what every conversation's lines pass through.
            Locator multiplexer = page.locator("#actors-tree .actor-name")
                    .filter(new Locator.FilterOptions().setHasText("outputMultiplexer")).first();
            multiplexer.waitFor(new Locator.WaitForOptions().setTimeout(20_000));
            multiplexer.click();

            check(page.locator("#tab-panel-log-search.active").count() == 1,
                    "clicking outputMultiplexer opens Log Search");

            FrameLocator panel = page.frameLocator("#tab-panel-log-search iframe");
            panel.locator("#q").fill(QUERY);
            panel.locator("#go").click();
            Locator conversation = panel.locator(".card.conversation").first();
            conversation.waitFor(new Locator.WaitForOptions().setTimeout(20_000));
            check(panel.locator(".card.conversation").count() > 0, "the conversations about it are listed: "
                    + panel.locator("#status").textContent());

            conversation.locator(".fold").click();
            conversation.locator(".turn .item").first().click();
            conversation.locator(".whole pre").first().waitFor(new Locator.WaitForOptions().setTimeout(20_000));
            check(!conversation.locator(".whole pre").first().textContent().isBlank(),
                    "a turn of a conversation is read whole, question and answer");

            panel.locator("[data-mode=messages]").click();
            Locator hit = panel.locator(".card.hit").first();
            hit.waitFor(new Locator.WaitForOptions().setTimeout(20_000));
            check(hit.locator(".snippet").textContent().toLowerCase().contains(QUERY.toLowerCase()),
                    "By message shows the text around the match");
            hit.locator(".fold").click();
            hit.locator(".entry").first().click();
            page.waitForTimeout(1_000);
            check(!panel.locator("#reading-body").textContent().isBlank(), "and a message of its turn can be read");

            // The version shown is read again without anything else on the page changing.
            page.locator("#tab-panel-log-search .panel-reload").click();
            page.waitForTimeout(2_000);
            check(page.locator("#tab-panel-log-search .panel-error").count() == 0, "Reload reads the jar again: "
                    + page.locator("#tab-panel-log-search .panel-state").textContent());
            check(panel.locator("#q").isVisible(), "and the screen is there again");

            // Open puts a conversation that still exists in the centre pane.
            panel.locator("#q").fill(QUERY);
            panel.locator("#go").click();
            panel.locator(".card.conversation").first().waitFor(new Locator.WaitForOptions().setTimeout(20_000));
            Locator open = panel.locator(".card.conversation:has(.open)").first();
            if (open.count() > 0) {
                String name = open.getAttribute("data-name");
                open.locator(".open").click();
                page.waitForTimeout(1_000);
                String shown = String.valueOf(page.evaluate(
                        "() => { const a = window.chatUiGetActiveChat(); return a.projectId + '/chat-' + a.chatId; }"));
                check(name.equals(shown), "Open shows " + name + " in the centre pane: " + shown);
            }

            check(errors.isEmpty(), "no JavaScript errors: " + errors);
        } finally {
            page.close();
        }
    }

    private static void check(boolean ok, String message) {
        if (ok) {
            passed++;
            System.out.println("  PASS: " + message);
        } else {
            failed++;
            System.out.println("  FAIL: " + message);
        }
    }
}
