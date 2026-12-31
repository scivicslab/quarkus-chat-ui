import com.microsoft.playwright.*;
import com.microsoft.playwright.options.LoadState;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Browser check of the Mic button beside the message box (VoiceInputInChatUi_261231_oo01). Chromium plays a WAV file as
 * its microphone, so what is recorded, converted, sent and written down is real speech. Java Playwright, outside the
 * Maven build.
 *
 * <ol>
 * <li>The words land at the cursor of a half-written message, and nothing is sent, by the buttons or by the keyboard.</li>
 * <li>A recording is thrown away when another conversation is shown, while it is made and while it is written down.</li>
 * <li>No speech, an unreachable server, a refused microphone and a plain http address are said, and the message is kept.</li>
 * <li>A recording ends by itself at the time limit.</li>
 * <li>There is no Mic button where no server can write a recording down.</li>
 * </ol>
 *
 * <pre>
 * java -cp playwright.jar e2e/VoiceInputCheck.java &lt;URL&gt; &lt;URL without dictation&gt; &lt;directory of en.wav and ja-en.wav&gt;
 * </pre>
 *
 * The first URL is a throwaway instance whose {@code chat-ui.servers} has a GPU broker with {@code dictation-whisper}, the
 * second one an instance that has only e2e/ScriptedModelServer.java. Exits 0 when every check passes, and writes
 * screenshots to /tmp/uitest/ (create the directory first).
 */
public class VoiceInputCheck {

    static final Path SHOTS = Path.of("/tmp/uitest");
    static String base;
    static int failures = 0;

    static void check(boolean ok, String what, Object detail) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + what + "  " + detail);
        if (!ok) failures++;
    }

    /** A browser whose microphone is {@code wav} played once, Chromium's test beep, or not allowed. */
    static Browser browser(Playwright pw, String microphone) {
        List<String> args = new ArrayList<>(List.of("--use-fake-device-for-media-stream"));
        args.add(microphone.equals("denied") ? "--use-fake-ui-for-media-stream=deny" : "--use-fake-ui-for-media-stream");
        if (microphone.endsWith(".wav")) args.add("--use-file-for-fake-audio-capture=" + microphone + "%noloop");
        return pw.chromium().launch(new BrowserType.LaunchOptions().setArgs(args));
    }

    static Page open(Browser browser, String url, int width, List<Request> posts, String script) {
        BrowserContext ctx = browser.newContext(new Browser.NewContextOptions().setViewportSize(width, 800)
                .setHasTouch(width < 700).setIsMobile(width < 700));
        ctx.addInitScript("localStorage.setItem('chat-ui-last-project','project1');"
                + "localStorage.setItem('chat-ui-last-chat','01');" + script);
        Page page = ctx.newPage();
        page.setDefaultTimeout(10000);
        page.onPageError(e -> check(false, "no script error", e));
        page.onRequest(r -> {
            if (r.method().equals("POST") && (r.url().endsWith("/chat") || r.url().endsWith("/dictation") || r.url().contains("queue"))) posts.add(r);
        });
        page.navigate(url + "/");
        page.waitForLoadState(LoadState.DOMCONTENTLOADED);
        page.waitForFunction("() => document.querySelectorAll('#model-select option').length > 0");
        page.waitForFunction("() => window.chatUiCurrentChatId() === '01'");
        return page;
    }

    static Page open(Browser browser, int width, String script) {
        Page page = open(browser, base, width, new ArrayList<>(), script);
        page.waitForSelector("#mic-btn:visible");
        return page;
    }

    static String mic(Page page) { return page.locator("#mic-btn").textContent(); }

    static String box(Page page) { return page.locator("#prompt-input").inputValue(); }

    static String note(Page page) { return page.locator("#mic-note").textContent(); }

    static void record(Page page, int ms) {
        page.click("#mic-btn");
        page.waitForSelector("#mic-btn.recording");
        page.waitForTimeout(ms);
    }

    static void waitIdle(Page page) {
        page.waitForFunction("() => { const b = document.getElementById('mic-btn'); return b.textContent === '🎤' && !b.disabled; }",
                null, new Page.WaitForFunctionOptions().setTimeout(20000));
    }

    static void dictate(Page page, int ms) {
        record(page, ms);
        page.click("#mic-btn");
        waitIdle(page);
    }

    /** Whether the row under the message box fits the window and nothing in it lies over something else. */
    static boolean fits(Page page) {
        return (Boolean) page.evaluate("() => { const r = [...document.querySelectorAll('#input-toolbar-left button, #send-group, #cancel-btn')]"
                + ".map(e => e.getBoundingClientRect()).filter(b => b.width);"
                + "return document.documentElement.scrollWidth <= innerWidth && r.every(b => b.left >= 0 && b.right <= innerWidth + 0.5)"
                + "&& r.every((a, i) => r.every((b, j) => i >= j || a.right <= b.left + 0.5 || b.right <= a.left + 0.5"
                + " || a.bottom <= b.top + 0.5 || b.bottom <= a.top + 0.5)); }");
    }

    /** The row on the narrowest phone, also while the AI answers. */
    static void fitsNarrow(Page page, int width, String at) {
        if (width >= 700) return;
        page.evaluate("() => { document.getElementById('activity-label').textContent = 'thinking…'; }");
        boolean ok = fits(page);
        page.setViewportSize(360, 800);
        ok &= fits(page);
        shot(page, "mic-narrow-" + at.replaceAll(".* ", ""));
        check(ok, at + ": the row fits while the AI answers, down to 360 wide", "");
        page.setViewportSize(width, 800);
        page.evaluate("() => { document.getElementById('activity-label').textContent = ''; }");
    }

    static void shot(Page page, String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve(name + ".png")));
    }

    static void spoken(Playwright pw, String wav, int width, String... words) {
        try (Browser browser = browser(pw, wav)) {
            List<Request> posts = new ArrayList<>();
            Page page = open(browser, base, width, posts, "");
            page.waitForSelector("#mic-btn:visible");
            String at = width + " " + Path.of(wav).getFileName() + ": ";
            check(fits(page), at + "the row fits", "");
            shot(page, "mic-idle-" + width);
            fitsNarrow(page, width, at + "idle");
            page.fill("#prompt-input", "Question: Thank you.");
            page.evaluate("() => document.getElementById('prompt-input').setSelectionRange(10, 10)");
            record(page, 2300);
            check(mic(page).equals("Stop 0:02"), at + "the button counts the seconds", mic(page));
            check(page.locator("#send-btn").isDisabled() && page.locator("#queue-btn").isDisabled(), at + "nothing can be sent meanwhile", "");
            page.focus("#prompt-input");
            for (String keys : List.of("Shift+Enter", "Control+Shift+Enter", "Control+Enter")) {
                page.keyboard().press(keys);
            }
            page.waitForTimeout(300);
            check(posts.isEmpty() && box(page).strip().equals("Question: Thank you."), at + "not by the keyboard either", box(page));
            page.fill("#prompt-input", "Question: Thank you.");
            page.evaluate("() => document.getElementById('prompt-input').setSelectionRange(10, 10)");
            check(fits(page), at + "the row fits while recording", "");
            shot(page, "mic-recording-" + width);
            fitsNarrow(page, width, at + "recording");
            page.waitForTimeout(3000);
            long t0 = System.nanoTime();
            page.click("#mic-btn");
            waitIdle(page);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            String text = box(page);
            boolean heard = text.startsWith("Question: ") && text.endsWith(" Thank you.");
            for (String w : words) heard &= text.toLowerCase().contains(w);
            check(heard, at + "the words are at the cursor", text + " (" + ms + " ms)");
            check(posts.size() == 1 && posts.get(0).url().endsWith("/api/dictation"), at + "one recording sent, no message",
                    posts.stream().map(Request::url).toList());
            byte[] body = posts.get(0).postDataBuffer();
            ByteBuffer b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
            check(b.getInt(24) == 16000 && b.getShort(22) == 1 && b.getShort(34) == 16 && b.getInt(40) == body.length - 44,
                    at + "it is WAV, 16 kHz, 16 bit, mono", body.length + " bytes");
            check(page.locator("#send-btn").isEnabled() && page.locator("#queue-btn").isEnabled(), at + "the message can be sent now", "");
            shot(page, "mic-written-" + width);
        }
    }

    static void failures(Playwright pw) {
        try (Browser browser = browser(pw, "beep")) {
            Page page = open(browser, 390, "");
            page.fill("#prompt-input", "draft");
            dictate(page, 1500);
            check(page.locator("#mic-note").isVisible(), "the reason is visible", "");
            check(note(page).equals("No speech was heard.") && box(page).equals("draft"), "no speech: said so, message kept", note(page));
            page.route("**/api/dictation", r -> r.fulfill(new Route.FulfillOptions().setStatus(502)));
            dictate(page, 500);
            check(note(page).startsWith("Could not turn") && box(page).equals("draft"), "server away: said so, message kept", note(page));
        }
        // The time limit, with a clock that runs a hundred times faster.
        try (Browser browser = browser(pw, "beep")) {
            Page page = open(browser, 1300, "const t0 = Date.now(), now = Date.now; Date.now = () => t0 + (now() - t0) * 100;");
            record(page, 0);
            waitIdle(page);
            check(note(page).equals("No speech was heard."), "stops by itself at the limit", note(page));
        }
        try (Browser browser = browser(pw, "denied")) {
            Page page = open(browser, 390, "");
            page.click("#mic-btn");
            page.waitForSelector("#mic-note.error");
            waitIdle(page);
            check(note(page).startsWith("The browser did not allow"), "not allowed: said so", note(page));
            page = open(browser, 1300, "Object.defineProperty(window, 'isSecureContext', { value: false });");
            page.click("#mic-btn");
            check(note(page).contains("http://localhost:"), "http address: said so", note(page));
        }
    }

    static void switching(Playwright pw, String wav) {
        try (Browser browser = browser(pw, wav)) {
            for (String when : List.of("recording", "writing")) {
                Page page = open(browser, 1300, "");
                Runnable[] late = new Runnable[1];
                if (when.equals("writing")) {
                    page.route("**/api/dictation", r -> late[0] = () -> r.fulfill(new Route.FulfillOptions()
                            .setContentType("application/json").setBody("{\"text\":\"spoken in chat-01\"}")));
                }
                page.fill("#prompt-input", "draft of chat-01");
                record(page, 1000);
                if (when.equals("writing")) {
                    page.click("#mic-btn");
                    page.waitForCondition(() -> late[0] != null);
                    check(mic(page).equals("Writing…") && page.locator("#mic-btn").isDisabled(), "says that it is being written down", mic(page));
                }
                page.evaluate("() => window.chatUiSwitchChat('project1', '02')");
                check(note(page).startsWith("The recording was discarded"), "switched while " + when + ": said so", note(page));
                if (late[0] != null) late[0].run();
                page.waitForTimeout(2500);
                check(box(page).isEmpty() && mic(page).equals("🎤") && page.locator("#send-btn").isEnabled(),
                        "switched while " + when + ": nothing arrives in the other conversation", "[" + box(page) + "]");
                page.evaluate("() => window.chatUiSwitchChat('project1', '01')");
                page.waitForTimeout(300);
                check(box(page).equals("draft of chat-01"), "switched while " + when + ": the draft is kept", box(page));
            }
        }
    }

    static void withoutDictation(Playwright pw, String url) {
        try (Browser browser = browser(pw, "beep")) {
            Page page = open(browser, url, 1300, new ArrayList<>(), "");
            page.waitForTimeout(1500);
            check(!page.locator("#mic-btn").isVisible(), "no Mic button without a dictation server", "");
        }
    }

    public static void main(String[] args) throws Exception {
        base = args[0];
        String voices = Path.of(args[2]).toAbsolutePath().toString();
        Files.createDirectories(SHOTS);
        HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base + "/api/projects/project1/chats/02?under=01"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
        try (Playwright pw = Playwright.create()) {
            spoken(pw, voices + "/en.wav", 1300, "difference between take part in and participate in");
            spoken(pw, voices + "/ja-en.wav", 390, "take part in", "使い方", "説明");
            switching(pw, voices + "/en.wav");
            failures(pw);
            withoutDictation(pw, args[1]);
        }
        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
