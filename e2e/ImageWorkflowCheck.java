import com.microsoft.playwright.*;
import com.microsoft.playwright.options.LoadState;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Browser check of a right-pane Workflow's image rows (ImageBackendComfyUi_261223_oo01), against a throwaway instance.
 *
 * <p>With a backend (the default mode): the instance runs with {@code -Dchat-ui.comfyui.url} pointing at
 * e2e/FakeComfyUiServer.java, whose request directory is given. Three image rows run A → B → C, C using {@code {{a}}} and
 * {@code {{b}}}. Checked: three image bubbles, each image drawn; each bubble's progress replaced in place at least three
 * times; C's graph holds B's path in its prompt, and the image uploaded for C is A's.</p>
 *
 * <p>With {@code --real}: the instance points at a real ComfyUI. One flux-schnell row: its bubble draws a
 * 1024x1024 image, and its progress was replaced at least once after the first notice.</p>
 *
 * <p>With {@code --no-backend}: the instance runs without {@code chat-ui.comfyui.url}. Steps [image, send AFTER-IMAGE]:
 * the image row fails and the run goes on to the send.</p>
 *
 * <pre>
 * java -cp e2e.jar e2e/ImageWorkflowCheck.java http://localhost:28979 /tmp/fakecomfy
 * java -cp e2e.jar e2e/ImageWorkflowCheck.java http://localhost:28979 --no-backend
 * java -cp e2e.jar e2e/ImageWorkflowCheck.java http://localhost:28979 --real
 * </pre>
 *
 * Exits 0 when every check passes; writes a screenshot to /tmp/uitest/.
 */
public class ImageWorkflowCheck {

    static String base;
    static int failures = 0;
    static final HttpClient http = HttpClient.newHttpClient();

    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
        if (!ok) failures++;
    }

    static String post(String path, String json) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString());
        System.out.println("POST " + path + " -> " + r.statusCode() + " " + r.body());
        return r.body();
    }

    static String get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    /** Waits for the run to reach the end; @return the last status */
    static String waitForEnd(String chat) throws Exception {
        String status = "";
        for (int i = 0; i < 1200; i++) {
            status = get("/api/projects/" + chat + "/workflow/status");
            if (status.contains("\"running\":false") && status.contains("\"current\":\"end\"")) return status;
            Thread.sleep(500);
        }
        return status;
    }

    public static void main(String[] args) throws Exception {
        base = args[0];
        boolean noBackend = args.length > 1 && args[1].equals("--no-backend");
        boolean real = args.length > 1 && args[1].equals("--real");
        Path fakeDir = noBackend || real ? null : Path.of(args[1]);
        String chat = "project1/chats/01";
        Files.createDirectories(Path.of("/tmp/uitest"));
        try (Playwright pw = Playwright.create()) {
            Browser browser = pw.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true));
            Page page = browser.newContext(new Browser.NewContextOptions().setViewportSize(1400, 1000)).newPage();
            List<String> errors = new java.util.ArrayList<>();
            page.onPageError(e -> errors.add(String.valueOf(e)));
            page.navigate(base + "/");
            page.waitForLoadState(LoadState.DOMCONTENTLOADED);
            page.waitForSelector("#actors-tree .actor-name");
            page.waitForFunction("() => document.querySelectorAll('#model-select option').length > 0");
            // Counts every change of a job's bubble as it happens, and every bubble a job ever had.
            page.evaluate("""
                () => {
                  window.__jobBubbles = {};
                  new MutationObserver(() => {
                    document.querySelectorAll('[data-image-job]').forEach(b => {
                      const j = b.getAttribute('data-image-job');
                      window.__jobBubbles[j] = (window.__jobBubbles[j] || new Set()).add(b);
                    });
                  }).observe(document.body, {childList: true, subtree: true});
                }""");

            if (real) {
                post("/api/projects/" + chat + "/workflow/run", """
                    {"steps": [{"actions": [{"action": "image", "path": "flux-schnell", "prompt": "a red bicycle leaning on a stone wall", "into": "a"}]}]}""");
                String status = waitForEnd(chat);
                System.out.println("status: " + status);
                check(status.contains("\"current\":\"end\"") && status.contains("(workflow finished)"), "the run finished");
                page.waitForFunction("() => Array.from(document.querySelectorAll('[data-image-job][data-image-done] img')).some(i => i.naturalWidth > 0)",
                        null, new Page.WaitForFunctionOptions().setTimeout(60000));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> jobs = (List<Map<String, Object>>) page.evaluate("""
                    () => Array.from(document.querySelectorAll('[data-image-job]')).map(b => ({
                      updates: Number(b.dataset.progressUpdates || 0),
                      imgs: Array.from(b.querySelectorAll('img')).map(i => ({path: i.getAttribute('data-local-path'), w: i.naturalWidth, h: i.naturalHeight}))
                    }))""");
                for (Map<String, Object> j : jobs) System.out.println("job " + j);
                check(jobs.size() == 1, "one image bubble: " + jobs.size());
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> imgs = jobs.isEmpty() ? List.of() : (List<Map<String, Object>>) jobs.get(0).get("imgs");
                check(imgs.size() == 1 && ((Number) imgs.get(0).get("w")).intValue() == 1024
                        && ((Number) imgs.get(0).get("h")).intValue() == 1024, "the bubble draws a 1024x1024 image");
                check(!jobs.isEmpty() && ((Number) jobs.get(0).get("updates")).intValue() >= 2,
                        "the progress was replaced at least once after the first notice");
                page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("/tmp/uitest/image-workflow-real.png")).setFullPage(true));
            } else if (noBackend) {
                post("/api/projects/" + chat + "/workflow/run", """
                    {"steps": [{"actions": [{"action": "image", "path": "flux-schnell", "prompt": "a red bicycle", "into": "a"}]},
                               {"actions": [{"action": "send", "prompt": "AFTER-IMAGE"}]}]}""");
                String status = waitForEnd(chat);
                System.out.println("status: " + status);
                check(status.contains("\"current\":\"end\""), "the run reached the end");
                page.waitForFunction("() => Array.from(document.querySelectorAll('.message.user')).some(m => m.textContent.includes('AFTER-IMAGE'))",
                        null, new Page.WaitForFunctionOptions().setTimeout(30000));
                check(true, "the image row failed and the run went on to the next step's send");
                check(page.querySelectorAll("[data-image-job] img").isEmpty(), "no image was drawn");
            } else {
                post("/api/projects/" + chat + "/workflow/run", """
                    {"steps": [
                      {"actions": [{"action": "image", "path": "flux-schnell", "prompt": "a red bicycle", "into": "a"}]},
                      {"actions": [{"action": "image", "path": "flux-schnell", "prompt": "a blue car", "into": "b"}]},
                      {"actions": [{"action": "image", "path": "img2img-flux-schnell", "prompt": "{{b}} next to {{a}}", "image": "{{a}}", "into": "c"}]}]}""");
                String status = waitForEnd(chat);
                System.out.println("status: " + status);
                check(status.contains("\"current\":\"end\""), "the run reached the end");
                page.waitForFunction("() => document.querySelectorAll('[data-image-job][data-image-done] img').length >= 3",
                        null, new Page.WaitForFunctionOptions().setTimeout(30000));
                Thread.sleep(1500);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> jobs = (List<Map<String, Object>>) page.evaluate("""
                    () => Array.from(document.querySelectorAll('[data-image-job]')).map(b => ({
                      job: b.getAttribute('data-image-job'),
                      updates: Number(b.dataset.progressUpdates || 0),
                      bubbles: (window.__jobBubbles[b.getAttribute('data-image-job')] || new Set()).size,
                      imgs: Array.from(b.querySelectorAll('img')).map(i => ({path: i.getAttribute('data-local-path'), nw: i.naturalWidth}))
                    }))""");
                for (Map<String, Object> j : jobs) System.out.println("job " + j);
                check(jobs.size() == 3, "three image bubbles: " + jobs.size());
                check(jobs.stream().allMatch(j -> ((Number) j.get("bubbles")).intValue() == 1), "each job kept one bubble");
                check(jobs.stream().allMatch(j -> ((Number) j.get("updates")).intValue() >= 3),
                        "each bubble's progress was replaced at least three times");
                @SuppressWarnings("unchecked")
                List<String> paths = jobs.stream().map(j -> (List<Map<String, Object>>) j.get("imgs"))
                        .filter(l -> l.size() == 1 && ((Number) l.get(0).get("nw")).intValue() == 64)
                        .map(l -> String.valueOf(l.get(0).get("path"))).toList();
                check(paths.size() == 3, "each bubble draws its 64x64 image: " + paths);

                String c = Files.readString(fakeDir.resolve("prompt-3.json"));
                check(paths.size() == 3 && c.contains(paths.get(1)) && c.contains(paths.get(0)),
                        "C's prompt holds the paths of B and A");
                check(c.contains("\"image\":\"uploaded-1.png\""), "C's graph loads the uploaded image");
                byte[] upload = Files.readAllBytes(fakeDir.resolve("upload-1.bin"));
                byte[] a = paths.isEmpty() ? new byte[0] : Files.readAllBytes(Path.of(paths.get(0)));
                check(a.length > 0 && indexOf(upload, a) >= 0, "the image uploaded for C is A's");
                page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("/tmp/uitest/image-workflow.png")).setFullPage(true));

                // The history: the images again after a reload.
                page.reload();
                page.waitForLoadState(LoadState.DOMCONTENTLOADED);
                page.waitForFunction("() => document.querySelectorAll('.message.assistant img').length >= 3",
                        null, new Page.WaitForFunctionOptions().setTimeout(30000));
                check(true, "after a reload the three images are drawn from the history");
            }
            check(errors.isEmpty(), "no page errors: " + errors);
            browser.close();
        }
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int k = 0; k < needle.length; k++) if (hay[i + k] != needle[k]) continue outer;
            return i;
        }
        return -1;
    }
}
