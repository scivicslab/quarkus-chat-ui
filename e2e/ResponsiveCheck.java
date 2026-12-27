import com.google.gson.JsonObject;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.LoadState;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Browser check of the responsive screen and of the four themes (ResponsiveLayout_261227_oo01). It opens the console at
 * a phone's, a tablet's and a PC's size and uses it by touch: chooses a conversation, sends a message, reads an answer
 * with a wide table and a long code line, opens every entry of the right pane, and drags the borders. It then
 * measures the contrast of every text shown, in every theme. Run against a throwaway instance whose database is empty and that talks to
 * e2e/ScriptedModelServer.java. Java Playwright, outside the Maven build.
 *
 * <pre>
 * java -cp playwright.jar e2e/ResponsiveCheck.java http://localhost:28979 chromium geometry.txt
 * java -cp playwright.jar e2e/ResponsiveCheck.java http://localhost:28979 webkit geometry.txt
 * </pre>
 *
 * The third argument holds the panes' positions at 1440x900. When the file does not exist it is written from the
 * screen under test, so the first run is made against the version whose layout is to be kept.
 *
 * The fourth argument picks parts by name. "images" is run only when named: it needs an instance that also has
 * -Dchat-ui.plugins=(the comfyui plugin) and -Dchat-ui.comfyui.url=(a FakeComfyUiServer drawing 1024 pixels).
 *
 * Exits 0 when every check passes, and writes screenshots to /tmp/uitest/ (create the directory first).
 */
public class ResponsiveCheck {

    record Size(String name, int width, int height, boolean touch) {
        boolean phone() { return width <= 699; }
        boolean overlay() { return width >= 700 && width <= 1099; }
    }

    static final List<Size> SIZES = List.of(
            new Size("phone", 390, 844, true), new Size("phone-landscape", 844, 390, true),
            new Size("tablet", 768, 1024, true), new Size("tablet-landscape", 1024, 768, true),
            new Size("pc", 1440, 900, false),
            new Size("small-landscape", 667, 375, true));

    static final List<String> THEMES = List.of("mist", "dusk", "black", "zenburn", "dracula", "chalkboard", "wine", "light-clean", "light-warm");
    static final List<String> OLD_DARK = List.of("dark-nord", "dark-blue", "dark-green", "dark-red");
    static final List<String> OLD_OTHER = List.of("dark-catppuccin", "light-blue", "light-green", "light-red", "no-such-theme");

    static String base = "http://localhost:28979";
    static String browserName = "chromium";
    static final HttpClient http = HttpClient.newHttpClient();
    static int failures = 0;

    interface Step { void run() throws Exception; }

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

    /** Runs a step; one that cannot be carried out, such as pressing a button that is not there, is a failure. */
    static void step(String what, Step s) {
        try {
            s.run();
        } catch (Exception | AssertionError e) {
            check(false, what + ": " + String.valueOf(e.getMessage()).lines().limit(12).toList());
        }
    }

    static void waitIdle(String chat) throws Exception {
        Thread.sleep(800);
        for (int i = 0; i < 120; i++) {
            if (rest("GET", "/api/projects/project1/chats/" + chat + "/status", null).contains("\"busy\":false")) return;
            Thread.sleep(500);
        }
        throw new IllegalStateException("chat-" + chat + " stayed busy");
    }

    /** What sticks out of the screen sideways, leaving out what is inside a frame that scrolls sideways. */
    static final String OUTSIDE = """
        () => {
          const w = document.documentElement.clientWidth, out = [];
          if (document.documentElement.scrollWidth > w + 1) out.push('page scrolls sideways: ' + document.documentElement.scrollWidth);
          for (const el of document.querySelectorAll('body *')) {
            if (el.closest('svg') && el.tagName.toLowerCase() !== 'svg') continue;
            const r = el.getBoundingClientRect();
            if (r.width < 1 || r.height < 1 || getComputedStyle(el).visibility === 'hidden') continue;
            if (r.right <= w + 1 && r.left >= -1) continue;
            let framed = false;
            for (let p = el.parentElement; p && p !== document.body; p = p.parentElement) {
              const c = getComputedStyle(p), q = p.getBoundingClientRect();
              if (/auto|scroll/.test(c.overflowX) && q.right <= w + 1 && q.left >= -1) { framed = true; break; }
            }
            if (!framed) out.push(el.tagName.toLowerCase() + (el.id ? '#' + el.id : '.' + el.className)
                + ' ' + Math.round(r.left) + '..' + Math.round(r.right));
          }
          return out.slice(0, 6);
        }""";

    /**
     * Texts whose contrast with what is behind them is under 4.5. A disabled control is left out, as the WCAG
     * criterion leaves it out.
     */
    static final String LOW_CONTRAST = """
        () => {
          const parse = s => {
            let m = /rgba?\\(([^)]+)\\)/.exec(s);
            if (m) { const v = m[1].split(/[ ,\\/]+/).filter(Boolean).map(Number); return [v[0], v[1], v[2], v.length > 3 ? v[3] : 1]; }
            m = /color\\(srgb ([^)]+)\\)/.exec(s);
            if (m) { const v = m[1].split(/[ \\/]+/).filter(Boolean).map(Number); return [v[0]*255, v[1]*255, v[2]*255, v.length > 3 ? v[3] : 1]; }
            throw new Error('unknown colour ' + s);
          };
          const over = (a, b) => [0, 1, 2].map(i => a[i] * a[3] + b[i] * (1 - a[3])).concat([1]);
          const lum = c => { const f = c.slice(0, 3).map(v => { v /= 255; return v <= .03928 ? v / 12.92 : Math.pow((v + .055) / 1.055, 2.4); });
            return .2126 * f[0] + .7152 * f[1] + .0722 * f[2]; };
          const ratio = (a, b) => { const x = lum(a), y = lum(b); return (Math.max(x, y) + .05) / (Math.min(x, y) + .05); };
          const chain = el => { const c = []; for (let p = el; p; p = p.parentElement) c.unshift(p); return c; };
          const seen = new Map();
          const judge = (el, text, own) => {
            const r = el.getBoundingClientRect();
            if (r.width < 1 || r.height < 1) return;
            const s = getComputedStyle(el);
            if (s.visibility === 'hidden') return;
            if (el.closest(':disabled')) return;
            let bg = [255, 255, 255, 1], opacity = 1;
            for (const p of chain(el)) {
              const c = getComputedStyle(p);
              // An ancestor's opacity mixes the text and its own background with what is behind it alike.
              opacity *= Number(c.opacity);
              const b = parse(c.backgroundColor);
              bg = over([b[0], b[1], b[2], b[3] * opacity], bg);
            }
            const f = parse(own || s.color);
            const fg = over([f[0], f[1], f[2], f[3] * opacity], bg);
            const k = ratio(fg, bg);
            if (k < 4.5) seen.set(el.tagName.toLowerCase() + (el.id ? '#' + el.id : '.' + String(el.className.baseVal ?? el.className)),
                k.toFixed(2) + ' "' + text.trim().slice(0, 24) + '"');
          };
          const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
          while (walker.nextNode()) {
            const t = walker.currentNode, el = t.parentElement;
            if (!t.data.trim() || /^(script|style|option|textarea|noscript)$/i.test(el.tagName)) continue;
            if (/^\\p{Extended_Pictographic}\\uFE0F?$/u.test(t.data.trim()) && !/[\\u2190-\\u27BF]/.test(t.data)) continue;
            if (el.closest('svg')) judge(el, t.data, getComputedStyle(el).fill); else judge(el, t.data);
          }
          for (const el of document.querySelectorAll('input:not([type=checkbox]):not([type=radio]):not([type=file]), textarea, select')) {
            judge(el, el.value || el.placeholder || el.id, !el.value && el.placeholder ? getComputedStyle(el, '::placeholder').color : null);
          }
          return Array.from(seen, ([k, v]) => k + ' ' + v);
        }""";

    /** The page's own controls narrower or lower than a finger needs. */
    static final String SMALL_TARGETS = """
        () => Array.from(document.querySelectorAll('button, select, summary, input:not([type=checkbox]):not([type=file])')).filter(el => {
            const r = el.getBoundingClientRect();
            return r.width > 0 && r.height > 0 && getComputedStyle(el).visibility !== 'hidden' && r.height < 39.5;
          }).map(el => (el.id || el.className || el.tagName) + ' ' + Math.round(el.getBoundingClientRect().height)).slice(0, 8)""";

    static final String GEOMETRY = """
        () => ['left-dock', 'main-panel', 'splitter', 'right-panel'].map(id => {
            const r = document.getElementById(id).getBoundingClientRect();
            return id + ' ' + Math.round(r.left) + ' ' + Math.round(r.width); }).join('\\n')""";

    static Page open(BrowserContext ctx, List<String> errors) {
        Page page = ctx.newPage();
        page.setDefaultTimeout(5000);
        page.onPageError(e -> errors.add(String.valueOf(e)));
        page.navigate(base + "/");
        page.waitForLoadState(LoadState.DOMCONTENTLOADED);
        page.waitForSelector("#actors-tree .actor-name", new Page.WaitForSelectorOptions().setTimeout(20000)
                .setState(com.microsoft.playwright.options.WaitForSelectorState.ATTACHED));
        page.waitForFunction("() => document.querySelectorAll('#model-select option').length > 0");
        page.waitForTimeout(500);
        return page;
    }

    static BrowserContext context(Browser browser, Size s) {
        BrowserContext ctx = browser.newContext(new Browser.NewContextOptions().setViewportSize(s.width, s.height)
                .setHasTouch(s.touch).setIsMobile(s.touch).setDeviceScaleFactor(s.touch ? 2 : 1));
        ctx.addInitScript("if (!localStorage.getItem('chat-ui-last-chat')) {"
                + "localStorage.setItem('chat-ui-last-project','project1'); localStorage.setItem('chat-ui-last-chat','01'); }");
        return ctx;
    }

    static void press(Page page, Size s, String selector) {
        if (s.touch) page.locator(selector).first().tap(); else page.locator(selector).first().click();
        settle(page, 250);
    }

    /** Waits, then until nothing on the page is still moving: on a busy machine a pane takes longer to slide than its 0.2 s. */
    static void settle(Page page, int ms) {
        page.waitForTimeout(ms);
        page.waitForFunction("() => document.getAnimations().every(a => a.playState !== 'running' || a.effect.getTiming().iterations === Infinity)");
    }

    static void pane(Page page, Size s, String pane) {
        if (s.phone()) press(page, s, "#pane-tabs button[data-pane=" + pane + "]");
    }

    static void openList(Page page, Size s) {
        if (s.phone()) pane(page, s, "list");
        else if (s.overlay()) press(page, s, "#dock-toggle");
    }

    /** Whether the list comes to be shown, or hidden, within 5 s: on a busy machine a tap itself arrives late. */
    static boolean listBecomes(Page page, boolean shown) {
        for (int i = 0; i < 50 && onScreen(page, "#left-dock") != shown; i++) page.waitForTimeout(100);
        settle(page, 0);
        return onScreen(page, "#left-dock") == shown;
    }

    static boolean onScreen(Page page, String selector) {
        return (Boolean) page.evaluate("""
            s => { const el = document.querySelector(s); if (!el) return false;
              const r = el.getBoundingClientRect();
              if (r.width < 1 || r.height < 1) return false;
              const x = Math.min(Math.max(r.left + r.width / 2, 0), innerWidth - 1), y = Math.min(Math.max(r.top + r.height / 2, 0), innerHeight - 1);
              const top = document.elementFromPoint(x, y);
              return r.right > 1 && r.left < innerWidth - 1 && r.top < innerHeight && !!top && el.contains(top); }""", selector);
    }

    /** Drags a handle by a finger: real touch input in Chromium, the same pointer events made by hand in WebKit. */
    static void drag(Page page, String selector, double dx, double dy) {
        BoundingBox b = page.locator(selector).boundingBox();
        double x = b.x + b.width / 2, y = b.y + b.height / 2;
        if ("chromium".equals(browserName)) {
            CDPSession cdp = page.context().newCDPSession(page);
            touch(cdp, "touchStart", x, y);
            for (int i = 1; i <= 5; i++) touch(cdp, "touchMove", x + dx * i / 5, y + dy * i / 5);
            touch(cdp, "touchEnd", 0, 0);
            // The session stays open: detaching it ends the page's touch emulation, and with it pointer: coarse.
        } else {
            page.evaluate("""
                a => { const el = document.querySelector(a.s);
                  const fire = (t, type, x, y) => t.dispatchEvent(new PointerEvent(type, { bubbles: true, cancelable: true,
                      pointerId: 77, pointerType: 'touch', isPrimary: true, button: 0, buttons: type === 'pointerup' ? 0 : 1, clientX: x, clientY: y }));
                  fire(el, 'pointerdown', a.x, a.y);
                  for (let i = 1; i <= 5; i++) fire(el, 'pointermove', a.x + a.dx * i / 5, a.y + a.dy * i / 5);
                  fire(el, 'pointerup', a.x + a.dx, a.y + a.dy); }""",
                    Map.of("s", selector, "x", x, "y", y, "dx", dx, "dy", dy));
        }
        page.waitForTimeout(300);
    }

    static void touch(CDPSession cdp, String type, double x, double y) {
        com.google.gson.JsonArray points = new com.google.gson.JsonArray();
        if (!"touchEnd".equals(type)) {
            JsonObject p = new JsonObject();
            p.addProperty("x", x);
            p.addProperty("y", y);
            points.add(p);
        }
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.add("touchPoints", points);
        cdp.send("Input.dispatchTouchEvent", o);
    }

    static double width(Page page, String selector) { return page.locator(selector).boundingBox().width; }
    static double height(Page page, String selector) { return page.locator(selector).boundingBox().height; }

    static void shot(Page page, String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("/tmp/uitest/" + browserName + "-" + name + ".png")));
    }

    static void inside(Page page, String what) {
        List<?> out = (List<?>) page.evaluate(OUTSIDE);
        check(out.isEmpty(), what + ": nothing is outside the screen" + (out.isEmpty() ? "" : " " + out));
    }

    @SuppressWarnings("unchecked")
    static List<String> entries(Page page) {
        return (List<String>) page.evaluate("() => { const s = document.getElementById('right-tab-select'), p = document.getElementById('console-root').dataset.perspective;"
                + " return Array.from(s.options).filter(o => o.dataset.perspective === p).map(o => o.value); }");
    }

    static String node(String name) { return "#actors-tree .actor-label[title^='" + name + "\\00000a'] .actor-name"; }

    /** The errands a person runs, at one screen size. */
    static void walk(Browser browser, Size s) {
        String at = s.name + " " + s.width + "x" + s.height;
        System.out.println("== " + at);
        List<String> errors = new ArrayList<>();
        try (BrowserContext ctx = context(browser, s)) {
            Page page = open(ctx, errors);
            shot(page, s.name + "-1-start");
            step(at + " start", () -> {
                inside(page, at + " start");
                check(onScreen(page, "#prompt-input") && onScreen(page, "#send-btn"), at + ": the input and Send are on the screen at the start");
                check(height(page, "#chat-area") >= 90, at + ": the messages have room: " + height(page, "#chat-area") + "px high");
                if (s.phone()) check(!onScreen(page, "#left-dock") && !onScreen(page, "#right-panel"), at + ": only the conversation is shown");
                if (s.overlay()) check(!onScreen(page, "#left-dock") && onScreen(page, "#right-panel"), at + ": the conversation and the right pane are shown");
            });
            step(at + " choose a conversation", () -> {
                openList(page, s);
                check(listBecomes(page, true), at + ": the list opens");
                shot(page, s.name + "-2-list");
                inside(page, at + " list");
                if (s.overlay()) {
                    page.touchscreen().tap(s.width - 20, s.height / 2.0);
                    settle(page, 600);
                    check(listBecomes(page, false), at + ": pressing outside closes the list");
                    openList(page, s);
                    listBecomes(page, true);
                }
                press(page, s, node("project1/chat-02"));
                settle(page, 500);
                check(page.locator("#chat-identity-id").innerText().contains("chat-02") && onScreen(page, "#prompt-input"),
                        at + ": choosing chat-02 shows it");
                if (s.width < 1100) check(listBecomes(page, false), at + ": the list is out of the way after the choice");
            });
            step(at + " send", () -> {
                page.fill("#prompt-input", "WIDE-SHOW at " + s.name);
                press(page, s, "#send-btn");
                waitIdle("02");
                page.waitForSelector("#chat-area .message.assistant:last-of-type table");
                page.waitForTimeout(500);
                shot(page, s.name + "-3-answer");
                inside(page, at + " answer");
                if (s.touch) check((Boolean) page.evaluate("() => { const p = document.createElement('i'); p.style.color = 'var(--accent-blue)'; document.body.append(p);"
                        + " const want = getComputedStyle(p).color; p.remove(); return getComputedStyle(document.querySelector('#send-btn')).backgroundColor === want; }"),
                        at + ": Send is back in its own colour after the tap");
                check((Boolean) page.evaluate("() => { const a = Array.from(document.querySelectorAll('#chat-area .message.assistant')).pop();"
                        + " return Array.from(a.querySelectorAll('td')).every(t => t.getBoundingClientRect().height < 200); }"),
                        at + ": the wide table is not squeezed");
            });
            if (s.touch) step(at + " touch targets", () -> {
                List<?> small = (List<?>) page.evaluate(SMALL_TARGETS);
                check(small.isEmpty(), at + ": buttons are at least 40px high in the conversation " + small);
                check((Boolean) page.evaluate("() => parseFloat(getComputedStyle(document.getElementById('prompt-input')).fontSize) >= 16"),
                        at + ": the input's letters are 16px, so iOS does not zoom");
            });
            step(at + " right pane entries", () -> {
                pane(page, s, "panel");
                for (String e : entries(page)) {
                    page.selectOption("#right-tab-select", e);
                    page.waitForTimeout(500);
                    check(onScreen(page, "#tab-" + e), at + ": " + e + " opens");
                    inside(page, at + " " + e);
                    if (s.phone()) shot(page, s.name + "-4-" + e);
                }
                page.selectOption("#right-tab-select", "logdb");
            });
            step(at + " Settings button", () -> {
                pane(page, s, "chat");
                press(page, s, "#chat-identity-settings");
                check(onScreen(page, "#chat-settings"), at + ": Settings shows the settings");
                pane(page, s, "chat");
            });
            step(at + " pin", () -> {
                press(page, s, "#chat-area .message.assistant[data-turn-id] .pin-check input");
                page.waitForSelector("#pinned-list .pin-card .pin-goto");
                page.waitForTimeout(400);
                check(onScreen(page, "#right-tab-select") && "pinned".equals(page.inputValue("#right-tab-select")), at + ": Pin shows the Pinned entry");
                inside(page, at + " pinned card");
                press(page, s, "#pinned-list .pin-goto");
                page.waitForTimeout(300);
                check(onScreen(page, "#chat-area"), at + ": Go to shows the conversation");
                pane(page, s, "panel");
                press(page, s, "#pinned-list .pin-unpin");
                pane(page, s, "chat");
            });
            step(at + " drag the input's border", () -> {
                double before = height(page, "#prompt-input");
                if (s.touch) drag(page, "#input-resize-handle", 0, -60);
                else mouseDrag(page, "#input-resize-handle", 0, -60);
                double after = height(page, "#prompt-input");
                check(after > before + 30, at + ": dragging makes the input higher: " + before + " -> " + after);
                if (s.touch) drag(page, "#input-resize-handle", 0, 60); else mouseDrag(page, "#input-resize-handle", 0, 60);
            });
            if (!s.phone()) step(at + " drag the splitter", () -> {
                double before = width(page, "#right-panel");
                if (s.touch) drag(page, "#splitter", -40, 0); else mouseDrag(page, "#splitter", 40, 0);
                double after = width(page, "#right-panel");
                // The right pane of a tablet starts near its smallest width, so there it is made wider instead.
                check(s.touch ? after > before + 20 : after < before - 20, at + ": dragging changes the right pane's width: " + before + " -> " + after);
                inside(page, at + " after dragging");
            });
            step(at + " project", () -> {
                openList(page, s);
                press(page, s, node("project1"));
                page.waitForTimeout(700);
                check(onScreen(page, "#project-panel"), at + ": choosing the project shows it");
                shot(page, s.name + "-5-project");
                inside(page, at + " project");
                double before = height(page, "#project-wf-list");
                if (s.touch) drag(page, "#project-wf-resize-handle", 0, s.height < 500 ? -20 : 60);
                else mouseDrag(page, "#project-wf-resize-handle", 0, 60);
                double after = height(page, "#project-wf-list");
                check(Math.abs(after - before) > 10, at + ": dragging changes the workflow list: " + before + " -> " + after);
                pane(page, s, "panel");
                for (String e : entries(page)) {
                    page.selectOption("#right-tab-select", e);
                    page.waitForTimeout(500);
                    check(onScreen(page, "#tab-" + e), at + ": " + e + " opens");
                    inside(page, at + " " + e);
                    if (s.phone()) shot(page, s.name + "-4-" + e);
                }
            });
            step(at + " timekeeper", () -> {
                openList(page, s);
                String tk = "#actors-tree .actor-label[title^='project1/chat-01.timekeeper'] .actor-name";
                press(page, s, tk);
                page.waitForTimeout(500);
                check(onScreen(page, "#timekeeper-panel"), at + ": choosing the timekeeper shows it");
                inside(page, at + " timekeeper");
            });
            step(at + " left views", () -> {
                openList(page, s);
                for (String v : List.of("graph", "extensions", "tree")) {
                    page.selectOption("#left-view-select", v);
                    page.waitForTimeout(700);
                    inside(page, at + " " + v);
                    if (s.phone()) shot(page, s.name + "-6-" + v);
                }
            });
            if (s.phone()) step(at + " saved widths", () -> {
                page.evaluate("() => { localStorage.setItem('chat-ui-centre-width-pct', '40'); localStorage.setItem('chat-ui-left-dock-width', '520'); }");
                page.reload();
                page.waitForTimeout(1500);
                openList(page, s);
                press(page, s, node("project1/chat-02"));
                page.waitForTimeout(500);
                check(Math.abs(width(page, "#main-panel") - s.width) < 2, at + ": a width saved on a PC is not used: " + width(page, "#main-panel"));
                inside(page, at + " with saved widths");
                check("40".equals(page.evaluate("() => localStorage.getItem('chat-ui-centre-width-pct')")), at + ": the saved width is kept");
            });
            check(errors.isEmpty(), at + ": no script error " + errors);
        } catch (Exception e) {
            check(false, at + ": " + e.getMessage());
        }
    }

    static void mouseDrag(Page page, String selector, double dx, double dy) {
        BoundingBox b = page.locator(selector).boundingBox();
        page.mouse().move(b.x + b.width / 2, b.y + b.height / 2);
        page.mouse().down();
        page.mouse().move(b.x + b.width / 2 + dx, b.y + b.height / 2 + dy, new Mouse.MoveOptions().setSteps(5));
        page.mouse().up();
        page.waitForTimeout(300);
    }

    static void geometry(Browser browser, Path file) throws Exception {
        Size pc = SIZES.get(4);
        try (BrowserContext ctx = context(browser, pc)) {
            Page page = open(ctx, new ArrayList<>());
            String now = (String) page.evaluate(GEOMETRY);
            if (!Files.exists(file)) {
                Files.writeString(file, now);
                System.out.println("recorded the panes at 1440x900: " + now.replace('\n', ';'));
            } else {
                check(Files.readString(file).equals(now), "pc 1440x900: the panes are where they were: " + now.replace('\n', ';'));
            }
        }
    }

    static void contrast(Page page, String what) {
        for (Frame f : page.frames()) {
            if (f != page.mainFrame() && !(Boolean) f.frameElement().isVisible()) continue;
            List<?> low = (List<?>) f.evaluate(LOW_CONTRAST);
            check(low.isEmpty(), what + (f == page.mainFrame() ? "" : " (frame)") + ": every text has a contrast of 4.5 or more"
                    + (low.isEmpty() ? "" : " " + low));
        }
    }

    static void themes(Browser browser) {
        System.out.println("== themes");
        Size pc = SIZES.get(4);
        step("themes offered", () -> {
            try (BrowserContext ctx = context(browser, pc)) {
                Page page = open(ctx, new ArrayList<>());
                Object names = page.evaluate("() => Array.from(document.querySelectorAll('#theme-select option')).map(o => o.textContent)");
                check(List.of("Mist", "Dusk", "Black", "Zenburn", "Dracula", "Chalkboard", "Wine", "Light Clean", "Light Warm").equals(names), "the menu offers the nine themes: " + names);
                check("mist".equals(theme(page)), "the first visit is in Mist: " + theme(page));
                for (String old : OLD_DARK) saved(page, old, "dusk");
                for (String old : OLD_OTHER) saved(page, old, "mist");
                for (String kept : THEMES) saved(page, kept, kept);
                saved(page, "forest", "chalkboard");
            }
        });
        for (String t : THEMES) step(t, () -> {
            try (BrowserContext ctx = context(browser, pc)) {
                Page page = open(ctx, new ArrayList<>());
                page.selectOption("#theme-select", t);
                page.waitForTimeout(400);
                press(page, pc, node("project1/chat-01"));
                page.waitForTimeout(800);
                contrast(page, t + " conversation");
                shot(page, "theme-" + t + "-chat");
                for (String e : entries(page)) {
                    page.selectOption("#right-tab-select", e);
                    page.waitForTimeout(700);
                    // Open what is folded, so that what it holds is measured too.
                    page.evaluate("e => document.querySelectorAll('#tab-' + e + ' details').forEach(d => { d.open = true; })", e);
                    page.waitForTimeout(700);
                    contrast(page, t + " " + e);
                    shot(page, "theme-" + t + "-" + e);
                }
                press(page, pc, node("project1"));
                page.waitForTimeout(700);
                step(t + " workflow", () -> { page.locator("#project-wf-list > *").first().click(); page.waitForTimeout(700); });
                for (String e : entries(page)) {
                    page.selectOption("#right-tab-select", e);
                    page.waitForTimeout(700);
                    contrast(page, t + " " + e);
                    shot(page, "theme-" + t + "-" + e);
                }
                for (String v : List.of("graph", "extensions")) {
                    page.selectOption("#left-view-select", v);
                    page.waitForTimeout(800);
                    contrast(page, t + " " + v);
                    shot(page, "theme-" + t + "-" + v);
                }
                page.selectOption("#left-view-select", "tree");
                page.waitForTimeout(700);
                press(page, pc, "#actors-tree .actor-label[title^='project1/chat-01.timekeeper'] .actor-name");
                page.waitForTimeout(700);
                contrast(page, t + " timekeeper");
                shot(page, "theme-" + t + "-timekeeper");
            }
        });
    }

    /**
     * The conversation's header on phones, with a model name as long as the real ones: the conversation and its model
     * at the left, and rows of controls of one height that all begin and end at the same two edges.
     */
    static final String HEADER = """
        () => {
          document.getElementById('chat-identity-provider').textContent = 'Local LLM';
          document.getElementById('chat-identity-model').textContent = 'google/gemma-4-26B-A4B-it';
          document.getElementById('chat-identity-window').textContent = '\u00b7 131K';
          const out = [], h = document.querySelector('#main-panel header'), box = h.getBoundingClientRect();
          const rect = id => document.getElementById(id).getBoundingClientRect();
          const ids = ['chat-identity-settings', 'save-chat-btn', 'clear-chat-btn', 'view-select'];
          const rows = new Map();
          for (const id of ids) {
            const r = rect(id), y = Math.round(r.top + r.height / 2);
            const k = [...rows.keys()].find(v => Math.abs(v - y) <= 2) ?? y;
            rows.set(k, (rows.get(k) || []).concat([r]));
            const e = document.getElementById(id);
            if (e.scrollWidth > e.clientWidth + 1) out.push(id + ' is cut');
          }
          const pad = parseFloat(getComputedStyle(h).paddingLeft), left = box.left + pad, right = box.right - pad;
          const first = rect('chat-identity-settings');
          for (const [y, r] of rows) {
            const l = Math.min(...r.map(q => q.left)), e = Math.max(...r.map(q => q.right));
            if (Math.abs(e - right) > 1) out.push('row at ' + y + ' ends at ' + Math.round(e) + ', not ' + Math.round(right));
            if (r[0].top !== first.top && Math.abs(l - left) > 1) out.push('row at ' + y + ' begins at ' + Math.round(l));
          }
          if (rows.size > (innerWidth < 360 ? 3 : 2)) out.push(rows.size + ' rows of controls');
          const line = ['provider', 'model', 'window'].map(x => rect('chat-identity-' + x));
          if (Math.max(...line.map(r => r.bottom)) - Math.min(...line.map(r => r.top)) > 26) out.push('the model is on more than one line');
          for (const x of ['id', 'provider']) if (Math.abs(rect('chat-identity-' + x).left - left) > 1) out.push(x + ' is not at the left edge');
          if (Math.max(...line.map(r => r.right), rect('chat-identity-id').right) > first.left) out.push('the model runs under Settings');
          return out;
        }""";

    /** The same header on a phone on its side and on a tablet: nothing hangs over the edge, and the model stays on one line. */
    static final String HEADER_WIDE = """
        () => {
          const out = [], h = document.querySelector('#main-panel header'), box = h.getBoundingClientRect();
          const rect = id => document.getElementById(id).getBoundingClientRect();
          if (h.scrollWidth > h.clientWidth + 1) out.push('scrolls sideways by ' + (h.scrollWidth - h.clientWidth));
          const mids = [];
          for (const id of ['chat-identity-settings', 'save-chat-btn', 'clear-chat-btn', 'view-select']) {
            const r = rect(id), y = r.top + r.height / 2;
            if (r.right > box.right + 1 || r.left < box.left - 1) out.push(id + ' is outside');
            if (!mids.some(v => Math.abs(v - y) <= 2)) mids.push(y);
          }
          if (mids.length > (innerHeight < 500 ? 1 : 2)) out.push(mids.length + ' rows of controls');
          const line = ['model', 'window'].map(x => rect('chat-identity-' + x));
          if (Math.abs(line[0].top - line[1].top) > 6 || line[0].height > 26) out.push('the model is on more than one line');
          if (line[0].width < 60) out.push('only ' + Math.round(line[0].width) + 'px of the model name');
          if (line[1].right > rect('chat-identity-settings').left) out.push('the model runs under Settings');
          return out;
        }""";

    /** Which messages are shown: one menu on every screen, and one stored choice. */
    static void view(Page page, String what) {
        check(page.locator("#view-select").isVisible() && page.locator("#view-mode button").count() == 0, what + ": the view is chosen by one menu");
        for (String mode : List.of("person", "all")) {
            page.selectOption("#view-select", mode);
            page.waitForTimeout(100);
            String at = (String) page.evaluate("() => document.getElementById('view-select').value + ' '"
                    + " + (document.getElementById('chat-area').classList.contains('person-only') ? 'person' : 'all')");
            check((mode + " " + mode).equals(at), what + ": choosing " + mode + " shows it: " + at);
        }
    }

    static void header(Browser browser) {
        for (int i : new int[] {0, 1, 2, 3, 4, 5}) {
            Size s = SIZES.get(i);
            try (BrowserContext ctx = context(browser, s)) {
                Page page = open(ctx, new ArrayList<>());
                view(page, s.name);
                page.evaluate(HEADER);
                if (s.width >= 700 && s.width < 1100 || s.height < 500) {
                    Object found = page.evaluate(HEADER_WIDE);
                    check(((List<?>) found).isEmpty(), s.name + ": the whole header is in view: " + found);
                }
                shot(page, "header-" + s.name);
            }
        }
        for (int w : new int[] {320, 360, 390, 414, 600}) {
            try (BrowserContext ctx = context(browser, new Size("header-" + w, w, 844, true))) {
                Page page = open(ctx, new ArrayList<>());
                Object found = page.evaluate(HEADER);
                check(((List<?>) found).isEmpty(), w + ": the header's rows are even: " + found);
                List<String> out = (List<String>) page.evaluate(OUTSIDE);
                check(out.isEmpty(), w + ": nothing sticks out with a long model name: " + out);
                shot(page, "header-" + w);
                view(page, String.valueOf(w));
            }
        }
    }

    static final String IMAGE_RUN = """
        {"steps": [{"actions": [{"action": "image", "path": "flux-schnell", "prompt": "a red bicycle", "into": "a"}]}]}""";

    /** Images sticking out of their bubble, or drawn smaller than one can see. */
    static final String IMAGE_FIT = """
        () => Array.from(document.querySelectorAll('[data-image-job] img')).flatMap(i => {
            const r = i.getBoundingClientRect(), b = i.closest('.message').getBoundingClientRect();
            return r.left < b.left - 1 || r.right > b.right + 1 || r.width < 60 || Math.abs(r.width - r.height) > 2
                ? [Math.round(r.width) + 'x' + Math.round(r.height) + ' in ' + Math.round(b.width)] : []; })""";

    /** Runs an image row in chat-02 and looks at its bubble while the image is made and once it is there. */
    static void imageBubble(Page page, String what, String shot, boolean colours) throws Exception {
        int before = page.locator("[data-image-job]").count();
        rest("POST", "/api/projects/project1/chats/02/workflow/run", IMAGE_RUN);
        page.waitForFunction("n => document.querySelectorAll('[data-image-job]:not([data-image-done]) img').length > 0"
                + " && document.querySelectorAll('[data-image-job]').length > n", before, new Page.WaitForFunctionOptions().setTimeout(20000));
        if (colours) contrast(page, what + " image in progress"); else inside(page, what + " image in progress");
        shot(page, shot + "-progress");
        page.waitForFunction("n => Array.from(document.querySelectorAll('[data-image-job][data-image-done] img')).filter(i => i.naturalWidth > 0).length > n",
                before, new Page.WaitForFunctionOptions().setTimeout(30000));
        page.waitForTimeout(500);
        if (colours) contrast(page, what + " image"); else inside(page, what + " image");
        List<?> bad = (List<?>) page.evaluate(IMAGE_FIT);
        check(bad.isEmpty(), what + ": the image fits its bubble " + bad);
        shot(page, shot + "-done");
    }

    /** Types an image row and a send that takes the image, with every field of theirs filled. */
    static void imageRows(Page page) {
        page.selectOption("#right-tab-select", "convworkflow");
        page.waitForSelector("#cwf-steps .cwf-step");
        page.locator("#cwf-new").click();
        page.locator("#cwf-steps .cwf-act button:has-text('Add action')").first().click();
        page.locator("#cwf-steps select.cwf-action").nth(0).selectOption("image");
        page.locator("#cwf-steps select.cwf-action").nth(1).selectOption("sendTo");
        page.waitForTimeout(300);
    }

    /**
     * The image rows of a Workflow and their bubbles, at every size and in every theme. Needs an instance whose
     * chat-ui.comfyui.url is a FakeComfyUiServer, so it runs only when the part "images" is asked for.
     */
    static void images(Browser browser) {
        for (Size s : SIZES) step(s.name + " images", () -> {
            try (BrowserContext ctx = context(browser, s)) {
                List<String> errors = new ArrayList<>();
                Page page = open(ctx, errors);
                openList(page, s);
                listBecomes(page, true);
                press(page, s, node("project1/chat-02"));
                settle(page, 500);
                imageBubble(page, s.name, "image-" + s.name, false);
                pane(page, s, "panel");
                imageRows(page);
                inside(page, s.name + " image rows");
                List<?> narrow = (List<?>) page.evaluate("() => Array.from(document.querySelectorAll('#cwf-steps .cwf-field')).filter(e => e.getBoundingClientRect().width < 90)"
                        + ".map(e => e.className + ' ' + Math.round(e.getBoundingClientRect().width))");
                check(page.locator("#cwf-steps .cwf-field").count() >= 5 && narrow.isEmpty(), s.name + ": the image row's fields can be read " + narrow);
                if (s.touch) {
                    List<?> small = (List<?>) page.evaluate(SMALL_TARGETS);
                    check(small.isEmpty(), s.name + ": the image row's controls are at least 40px high " + small);
                }
                page.locator("#cwf-steps").first().evaluate("e => { e.scrollTop = 0; }");
                shot(page, "image-rows-" + s.name);
                check(errors.isEmpty(), s.name + ": no script error " + errors);
            }
        });
        Size pc = SIZES.get(4);
        for (String t : THEMES) step(t + " images", () -> {
            try (BrowserContext ctx = context(browser, pc)) {
                Page page = open(ctx, new ArrayList<>());
                page.selectOption("#theme-select", t);
                press(page, pc, node("project1/chat-02"));
                settle(page, 500);
                imageBubble(page, t, "image-theme-" + t, true);
                imageRows(page);
                contrast(page, t + " image rows");
                shot(page, "image-rows-theme-" + t);
            }
        });
    }

    static Object theme(Page page) { return page.evaluate("() => document.documentElement.getAttribute('data-theme')"); }

    static void saved(Page page, String old, String expected) {
        page.evaluate("t => localStorage.setItem('chat-ui-theme', t)", old);
        page.reload();
        page.waitForTimeout(500);
        check(expected.equals(theme(page)) && expected.equals(page.inputValue("#theme-select")), "a saved " + old + " becomes " + expected + ": " + theme(page));
    }

    static void say(String chat, String text) throws Exception {
        rest("POST", "/api/projects/project1/chats/" + chat + "/chat", "{\"text\":\"" + text + "\"}");
        waitIdle(chat);
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0) base = args[0];
        if (args.length > 1) browserName = args[1];
        Path geometry = Path.of(args.length > 2 ? args[2] : "/tmp/uitest/geometry.txt");
        // chat-01 gets a conversation with a tool call, a choice and a plain answer; the sizes take turns on chat-02.
        rest("POST", "/api/projects/project1/chats/02", "{}");
        say("01", "HELLO-ONLY");
        say("01", "SCENARIO-M");
        say("01", "WIDE-SHOW");
        try (Playwright pw = Playwright.create()) {
            BrowserType type = "webkit".equals(browserName) ? pw.webkit() : pw.chromium();
            Browser browser = type.launch(new BrowserType.LaunchOptions().setHeadless(true));
            // The fourth argument picks parts, so that they can run at the same time, each on a server of its own.
            List<String> parts = args.length > 3 ? List.of(args[3].split(",")) : null;
            if (parts == null || parts.contains("geometry")) geometry(browser, geometry);
            for (Size s : SIZES) if (parts == null || parts.contains(s.name)) walk(browser, s);
            if (parts == null || parts.contains("themes")) themes(browser);
            if (parts == null || parts.contains("header")) header(browser);
            if (parts != null && parts.contains("images")) images(browser);
            browser.close();
        }
        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
