import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.LoadState;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Browser check of the redraw loop of a right-pane Workflow (ImageReviewLoop_261223_oo01), against a throwaway instance:
 * the model writes a prompt, the image backend draws it, the model looks at the image, and the run goes back to the
 * first row until the judgement is OK. The four rows are typed into the pane, saved, loaded back and run.
 *
 * <p>With the fakes (e2e/ScriptedModelServer.java, whose image directory is the third argument, and
 * e2e/FakeComfyUiServer.java, whose request directory is the second): the first judgement is bad and the second is OK.
 * Checked: two image bubbles and the end; ComfyUI got the model's reply as its prompt; the model got the image just
 * drawn. Then with a judgement that is never OK: five more images and the end.</p>
 *
 * <p>With {@code --real}: a real model and a real ComfyUI. First two rows (a car is drawn, and the model names the
 * vehicle it sees), then the four rows, which end after one to five images.</p>
 *
 * <pre>
 * java -cp e2e.jar e2e/ImageReviewLoopCheck.java http://localhost:28979 /tmp/fakecomfy /tmp/scripted-images
 * java -cp e2e.jar e2e/ImageReviewLoopCheck.java http://localhost:28979 --real
 * </pre>
 *
 * Exits 0 when every check passes; writes screenshots to /tmp/uitest/.
 */
public class ImageReviewLoopCheck {

    static final String WRITE = "石の壁に立てかけた赤い自転車の絵を描かせる英語のプロンプトを書いてください。"
            + "前の評価があれば、その指摘を直してください。プロンプトだけを答えてください。";
    static final String JUDGE = "この画像は、石の壁に立てかけた赤い自転車の絵として合格ですか。"
            + "合格なら OK とだけ答えてください。だめなら、直す点を書いてください。";
    static final String CHAT = "/api/projects/project1/chats/01";
    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient http = HttpClient.newHttpClient();
    static String base;
    static Page page;
    static int failures = 0;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
        if (!ok) failures++;
    }

    static String get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    /** Waits until the run is over; @return the last status */
    static JsonNode waitForEnd(int seconds) throws Exception {
        JsonNode status = null;
        for (int i = 0; i < seconds * 2; i++) {
            Thread.sleep(500);
            status = JSON.readTree(get(CHAT + "/workflow/status"));
            if (!status.path("running").asBoolean() && !status.path("current").asText().matches("0?")) break;
        }
        System.out.println("status: " + status);
        return status;
    }

    static ElementHandle action(int step, int k) {
        return page.querySelectorAll("#cwf-steps .cwf-step").get(step - 1).querySelectorAll(".cwf-act").get(k - 1);
    }

    /** Chooses action k of a step and types its fields, given as name, text, name, text. */
    static void type(int step, int k, String action, String... fields) {
        action(step, k).querySelector("select.cwf-action").selectOption(action);
        for (int i = 0; i < fields.length; i += 2) {
            String at = fields[i].equals("prompt") ? "textarea" : "input.cwf-" + fields[i];
            action(step, k).querySelector(at).fill(fields[i + 1]);
        }
    }

    static void addStep(int after) {
        page.querySelectorAll("#cwf-steps .cwf-step").get(after - 1)
                .querySelector(".cwf-step-foot button:has-text(\"Add step\")").click();
    }

    static void targets(int step, String next, String onFailure) {
        ElementHandle e = page.querySelectorAll("#cwf-steps .cwf-step").get(step - 1);
        e.querySelector("select.cwf-next:not(.cwf-onFailure)").selectOption(next);
        e.querySelector("select.cwf-onFailure").selectOption(onFailure);
    }

    /** What the pane shows: every action, field and target of every row. */
    static String shown() {
        return String.valueOf(page.evaluate("""
            () => JSON.stringify(Array.from(document.querySelectorAll('#cwf-steps .cwf-step')).map(s =>
              Array.from(s.querySelectorAll('select, input, textarea')).map(e => e.className + '=' + e.value)))"""));
    }

    static void typeLoop(String judge) {
        page.click("#cwf-new");
        type(1, 1, "limit", "count", "5");
        action(1, 1).querySelector("button:has-text(\"Add action\")").click();
        type(1, 2, "send", "into", "p", "prompt", WRITE);
        addStep(1);
        type(2, 1, "image", "path", "flux-schnell", "into", "a", "prompt", "{{p}}");
        addStep(2);
        type(3, 1, "send", "image", "{{a}}", "prompt", judge);
        addStep(3);
        type(4, 1, "check", "expect", "OK");
        targets(1, "2", "end");
        targets(2, "3", "end");
        targets(3, "4", "end");
        targets(4, "end", "1");
    }

    /** The paths of the images drawn so far, oldest first, once {@code atLeast} of them are drawn. */
    @SuppressWarnings("unchecked")
    static List<String> images(int atLeast) {
        try {
            page.waitForFunction("n => Array.from(document.querySelectorAll('[data-image-job][data-image-done] img')).filter(i => i.naturalWidth > 0).length >= n",
                    atLeast, new Page.WaitForFunctionOptions().setTimeout(30000));
        } catch (TimeoutError e) {
            System.out.println("fewer than " + atLeast + " images are drawn");
        }
        return (List<String>) page.evaluate("() => Array.from(document.querySelectorAll('[data-image-job][data-image-done] img')).map(i => i.getAttribute('data-local-path'))");
    }

    /** The text of the last reply, without the lines under it (duration, session, turn, the Pin box). */
    static String lastReply() {
        String shown = String.valueOf(page.evaluate("() => { const m = Array.from(document.querySelectorAll('.message.assistant')).filter(x => !x.querySelector('[data-image-job]') && !x.matches('[data-image-job]')); return m.length ? m[m.length - 1].innerText : ''; }"));
        int under = shown.indexOf("\nDuration:");
        return (under < 0 ? shown : shown.substring(0, under)).strip().replaceFirst("\\s*\\nPin$", "").strip();
    }

    static void screenshot(String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("/tmp/uitest/" + name + ".png")).setFullPage(true));
    }

    /** Whether the run reached the end. Its outcome is not read: it keeps the text of the last action that failed. */
    static boolean finished(JsonNode status) {
        return !status.path("running").asBoolean() && status.path("current").asText().equals("end");
    }

    public static void main(String[] args) throws Exception {
        base = args[0];
        boolean real = args[1].equals("--real");
        Files.createDirectories(Path.of("/tmp/uitest"));
        try (Playwright pw = Playwright.create()) {
            Browser browser = pw.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true));
            page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1600, 1300)).newPage();
            List<String> errors = new ArrayList<>();
            page.onPageError(e -> errors.add(String.valueOf(e)));
            page.navigate(base + "/");
            page.waitForLoadState(LoadState.DOMCONTENTLOADED);
            page.waitForSelector("#actors-tree .actor-name");
            page.waitForFunction("() => document.querySelectorAll('#model-select option').length > 0");
            page.evaluate("() => { const s = Array.from(document.querySelectorAll('select')).find(x => x.querySelector('option[value=convworkflow]')); s.value = 'convworkflow'; s.dispatchEvent(new Event('change')); }");
            page.waitForSelector("#cwf-steps .cwf-step");

            int before = 0;
            if (real) {
                page.click("#cwf-new");
                type(1, 1, "image", "path", "flux-schnell", "into", "a", "prompt", "a blue car on a road");
                addStep(1);
                type(2, 1, "send", "image", "{{a}}", "prompt", "この画像に写っている乗り物は何ですか。英語の 1 語だけで答えてください。");
                targets(1, "2", "end");
                targets(2, "end", "end");
                page.click("#cwf-run");
                check(finished(waitForEnd(600)), "the two rows finished");
                before = images(1).size();
                System.out.println("the model saw: " + lastReply() + " in " + images(1));
                check(before == 1, "one image is drawn");
                check(lastReply().toLowerCase().contains("car"), "the model names the car it was shown");
                screenshot("image-review-car");
            }

            typeLoop(JUDGE);
            String typed = shown();
            page.fill("#cwf-name", "draw-until-ok");
            page.click("#cwf-save");
            page.waitForFunction("() => Array.from(document.querySelectorAll('#cwf-load option')).some(o => o.value === 'draw-until-ok')");
            page.click("#cwf-new");
            page.selectOption("#cwf-load", "draw-until-ok");
            page.waitForFunction("() => document.querySelectorAll('#cwf-steps .cwf-step').length === 4");
            check(shown().equals(typed), "the saved rows come back as typed: " + shown());

            page.click("#cwf-run");
            JsonNode status = waitForEnd(1200);
            check(finished(status), "the loop finished");
            if (real) {
                List<String> drawn = images(before + 1);
                int n = drawn.size() - before;
                System.out.println("images: " + drawn);
                System.out.println("last reply: " + lastReply());
                check(n >= 1 && n <= 5, "one to five images: " + n);
                screenshot("image-review-real");
            } else {
                check(lastReply().equals("OK"), "the last judgement is OK: " + lastReply());
                Path comfy = Path.of(args[1]);
                Path judged = Path.of(args[2]);
                List<String> drawn = images(2);
                check(drawn.size() == 2, "a bad judgement and a good one draw two images: " + drawn);
                for (int i = 1; i <= Math.min(2, drawn.size()); i++) {
                    String prompt = Files.readString(comfy.resolve("prompt-" + i + ".json"));
                    check(prompt.contains("\"a red bicycle leaning on a stone wall, take " + i + "\""),
                            "ComfyUI's prompt " + i + " is the model's reply");
                    String sent = Files.readString(judged.resolve("judged-" + i + ".txt")).strip();
                    String made = "data:image/png;base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of(drawn.get(i - 1))));
                    check(sent.equals(made), "the image the model judged in pass " + i + " is the one just drawn");
                }
                screenshot("image-review-loop");

                typeLoop(JUDGE + "NEVER-OK");
                page.click("#cwf-run");
                status = waitForEnd(300);
                check(finished(status), "the loop that never passes finished");
                drawn = images(7);
                check(drawn.size() == 7, "it drew five more images and stopped: " + (drawn.size() - 2));
                check(!Files.exists(comfy.resolve("prompt-8.json")), "ComfyUI got no sixth prompt");
                screenshot("image-review-never");
            }
            check(errors.isEmpty(), "no page errors: " + errors);
            browser.close();
        }
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
