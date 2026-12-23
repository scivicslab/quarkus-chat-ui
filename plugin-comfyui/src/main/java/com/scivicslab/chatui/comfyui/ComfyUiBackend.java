package com.scivicslab.chatui.comfyui;

import com.scivicslab.chatui.plugin.GraphTemplate;
import com.scivicslab.chatui.plugin.ImageBackend;
import com.scivicslab.chatui.plugin.ImageProgress;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * ComfyUI as an image backend ({@code ImageBackendComfyUi_261223_oo01}).
 *
 * <p>One run: a value that is an existing local image file is uploaded with {@code POST /upload/image} and replaced by
 * the name the server gives it; {@code {{seed}}} gets a random value when none is given; the filled graph is sent with
 * {@code POST /prompt}; the server's WebSocket {@code /ws} reports the steps and sends previews while it runs; and once
 * {@code /history/<id>} lists the outputs, each is fetched with {@code GET /view} and saved in the output directory.
 * Without the WebSocket the run still works: it learns the end from {@code /history} alone, without progress.</p>
 */
public final class ComfyUiBackend implements ImageBackend {

    private static final Logger LOG = Logger.getLogger(ComfyUiBackend.class.getName());

    /** How long one run may take, from sending the graph to the outputs being listed. */
    static final Duration RUN_TIMEOUT = Duration.ofMinutes(10);
    /** How often {@code /history} is read while waiting. */
    private static final long POLL_MILLIS = 500;

    /** One image the server lists among a run's outputs. */
    public record Output(String filename, String subfolder, String type) { }

    /** A preview the WebSocket sent: its file extension and its bytes. */
    public record Preview(String extension, byte[] bytes) { }

    private final URI base;
    private final HttpClient http;

    /** @param base the server, such as {@code http://192.168.5.19:8188} */
    public ComfyUiBackend(URI base) {
        String s = base.toString();
        this.base = URI.create(s.endsWith("/") ? s.substring(0, s.length() - 1) : s);
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    @Override
    public String id() {
        return "comfyui";
    }

    @Override
    public List<Path> generate(String graphTemplate, Map<String, String> values, Path outDir,
                               Consumer<ImageProgress> progress) throws Exception {
        Files.createDirectories(outDir);
        Map<String, String> filled = new HashMap<>(values);
        if (graphTemplate.contains("{{seed}}") && !filled.containsKey("seed")) {
            filled.put("seed", String.valueOf(ThreadLocalRandom.current().nextLong(0, 1L << 48)));
        }
        for (Map.Entry<String, String> e : filled.entrySet()) {
            if (isLocalImage(e.getValue())) e.setValue(upload(Path.of(e.getValue())));
        }
        String graph = GraphTemplate.fill(graphTemplate, filled);

        String clientId = UUID.randomUUID().toString();
        Watch watch = new Watch(outDir, progress);
        WebSocket ws = connect(clientId, watch);
        String promptId = null;
        try {
            promptId = send(graph, clientId);
            watch.promptId.complete(promptId);
            List<Output> outputs = waitForOutputs(promptId, watch);
            List<Path> saved = new ArrayList<>();
            for (int i = 0; i < outputs.size(); i++) {
                Output o = outputs.get(i);
                Path file = outDir.resolve(shortId(promptId) + "-" + (i + 1) + "-" + safeName(o.filename()));
                Files.write(file, view(o));
                saved.add(file.toAbsolutePath());
            }
            return saved;
        } finally {
            if (ws != null) ws.abort();
            if (promptId != null) removePreviews(outDir, promptId);
        }
    }

    /** @return the id the server gives the run */
    private String send(String graph, String clientId) throws IOException, InterruptedException {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(base.resolve("/prompt"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(promptBody(graph, clientId)))
                        .timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            throw new IOException("ComfyUI refused the graph (HTTP " + r.statusCode() + "): " + r.body());
        }
        return new JSONObject(r.body()).getString("prompt_id");
    }

    /**
     * Reads {@code /history} until the run's outputs are listed, the WebSocket tells it failed, or the time is up. Between
     * two reads it waits for the WebSocket's word that the run is over, at most {@link #POLL_MILLIS}; once that word has
     * come (the history is written just after it), it reads every {@link #POLL_MILLIS}.
     */
    private List<Output> waitForOutputs(String promptId, Watch watch) throws Exception {
        long deadline = System.nanoTime() + RUN_TIMEOUT.toNanos();
        CompletableFuture<Void> wake = watch.end;
        while (System.nanoTime() < deadline) {
            String failed = watch.failure.getNow(null);
            if (failed != null) throw new IOException("ComfyUI failed: " + failed);
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(base.resolve("/history/" + promptId))
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 200) {
                String failure = failureOf(r.body(), promptId);
                if (failure != null) throw new IOException("ComfyUI failed: " + failure);
                List<Output> outputs = outputsOf(r.body(), promptId);
                if (!outputs.isEmpty()) return outputs;
            }
            try {
                wake.get(POLL_MILLIS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException notYet) {
                // The WebSocket has not told the end (or has none): read the history again.
            }
            if (wake.isDone()) wake = new CompletableFuture<>();
        }
        throw new IOException("ComfyUI did not finish within " + RUN_TIMEOUT.toMinutes() + " minutes");
    }

    private byte[] view(Output o) throws IOException, InterruptedException {
        String q = "filename=" + enc(o.filename()) + "&subfolder=" + enc(o.subfolder()) + "&type=" + enc(o.type());
        HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(URI.create(base + "/view?" + q))
                .timeout(Duration.ofMinutes(1)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        if (r.statusCode() != 200) throw new IOException("ComfyUI did not give " + o.filename() + " (HTTP " + r.statusCode() + ")");
        return r.body();
    }

    /** Uploads a local image into the server's input directory; @return the name the graph refers to it by */
    private String upload(Path file) throws IOException, InterruptedException {
        String boundary = "----chatui" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        String head = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"image\"; filename=\"" + safeName(file.getFileName().toString()) + "\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n";
        body.writeBytes(head.getBytes(StandardCharsets.UTF_8));
        body.writeBytes(Files.readAllBytes(file));
        body.writeBytes(("\r\n--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"overwrite\"\r\n\r\ntrue\r\n"
                + "--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(base.resolve("/upload/image"))
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                        .timeout(Duration.ofMinutes(1)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            throw new IOException("ComfyUI did not take " + file + " (HTTP " + r.statusCode() + "): " + r.body());
        }
        JSONObject j = new JSONObject(r.body());
        String sub = j.optString("subfolder", "");
        return sub.isEmpty() ? j.getString("name") : sub + "/" + j.getString("name");
    }

    /** @return the WebSocket that reports the run, or {@code null} when it cannot be opened (the run goes on without it) */
    private WebSocket connect(String clientId, Watch watch) {
        String ws = base.toString().replaceFirst("^http", "ws") + "/ws?clientId=" + enc(clientId);
        try {
            return http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
                    .buildAsync(URI.create(ws), watch).get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            LOG.log(Level.FINE, "no progress from " + ws + ": " + e);
            return null;
        }
    }

    /**
     * What the WebSocket has told about the run; the listener itself. Its own fields are touched only by its callbacks,
     * which the WebSocket calls one at a time; what crosses to the waiting thread goes through the futures.
     */
    private static final class Watch implements WebSocket.Listener {
        private final Path outDir;
        private final Consumer<ImageProgress> progress;
        /** The run's id, once the server has given it; messages before that are not this run's to read. */
        final CompletableFuture<String> promptId = new CompletableFuture<>();
        /** Completed when the run is over, as the WebSocket tells it. */
        final CompletableFuture<Void> end = new CompletableFuture<>();
        /** Completed with the reason when the WebSocket tells the run failed. */
        final CompletableFuture<String> failure = new CompletableFuture<>();
        private final StringBuilder text = new StringBuilder();
        private final ByteArrayOutputStream binary = new ByteArrayOutputStream();
        private int previews;
        private int step;
        private int steps;
        private String latestPreview;

        Watch(Path outDir, Consumer<ImageProgress> progress) {
            this.outDir = outDir;
            this.progress = progress;
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                String msg = text.toString();
                text.setLength(0);
                onMessage(msg);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            byte[] part = new byte[data.remaining()];
            data.get(part);
            binary.writeBytes(part);
            if (last) {
                ByteBuffer frame = ByteBuffer.wrap(binary.toByteArray());
                binary.reset();
                previewOf(frame).ifPresent(this::onPreview);
            }
            ws.request(1);
            return null;
        }

        private void onMessage(String msg) {
            String id = promptId.getNow(null);
            if (id == null) return;
            try {
                Optional<ImageProgress> p = progressOf(msg, id, latestPreview);
                if (p.isPresent()) {
                    step = p.get().step();
                    steps = p.get().steps();
                    tell(p.get());
                } else if (isEnd(msg, id)) {
                    end.complete(null);
                } else {
                    JSONObject j = new JSONObject(msg);
                    if ("execution_error".equals(j.optString("type"))
                            && id.equals(j.optJSONObject("data", new JSONObject()).optString("prompt_id"))) {
                        JSONObject d = j.getJSONObject("data");
                        failure.complete(d.optString("exception_type", "error") + ": " + d.optString("exception_message", ""));
                        end.complete(null);
                    }
                }
            } catch (RuntimeException e) {
                LOG.log(Level.FINE, "unreadable ComfyUI message: " + msg, e);
            }
        }

        private void onPreview(Preview p) {
            String id = promptId.getNow(null);
            if (id == null || steps == 0) return;
            try {
                Path file = outDir.resolve(previewPrefix(id) + (++previews) + "." + p.extension());
                Files.write(file, p.bytes());
                latestPreview = file.toAbsolutePath().toString();
                tell(new ImageProgress(step, steps, latestPreview));
            } catch (IOException e) {
                LOG.log(Level.FINE, "could not keep a preview", e);
            }
        }

        private void tell(ImageProgress p) {
            try {
                progress.accept(p);
            } catch (RuntimeException e) {
                LOG.log(Level.FINE, "progress listener failed", e);
            }
        }
    }

    /** @return how the previews of a run are named, before their number */
    private static String previewPrefix(String promptId) {
        return shortId(promptId) + "-preview-";
    }

    /** The previews are only for the bubble while the run goes; the outputs replace them. */
    private static void removePreviews(Path outDir, String promptId) {
        String prefix = previewPrefix(promptId);
        try (var files = Files.list(outDir)) {
            for (Path p : files.filter(f -> f.getFileName().toString().startsWith(prefix)).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException ignored) {
            // A preview left behind is harmless.
        }
    }

    /** @return the body of {@code POST /prompt} for the filled graph */
    static String promptBody(String graph, String clientId) {
        return new JSONObject().put("prompt", new JSONObject(graph)).put("client_id", clientId).toString();
    }

    /** @return the step a {@code progress} message of this run tells, with the latest preview; empty for any other */
    static Optional<ImageProgress> progressOf(String msg, String promptId, String preview) {
        JSONObject j = new JSONObject(msg);
        if (!"progress".equals(j.optString("type"))) return Optional.empty();
        JSONObject d = j.optJSONObject("data");
        if (d == null || !promptId.equals(d.optString("prompt_id"))) return Optional.empty();
        return Optional.of(new ImageProgress(d.optInt("value"), d.optInt("max"), preview));
    }

    /** @return whether the message says this run has finished: {@code executing} with no node */
    static boolean isEnd(String msg, String promptId) {
        JSONObject j = new JSONObject(msg);
        if (!"executing".equals(j.optString("type"))) return false;
        JSONObject d = j.optJSONObject("data");
        return d != null && d.isNull("node") && promptId.equals(d.optString("prompt_id"));
    }

    /** @return the image of a binary frame that is a preview: event 1, then format 1 (jpeg) or 2 (png), then the bytes */
    static Optional<Preview> previewOf(ByteBuffer frame) {
        if (frame.remaining() < 8) return Optional.empty();
        int event = frame.getInt();
        int format = frame.getInt();
        if (event != 1) return Optional.empty();
        byte[] bytes = new byte[frame.remaining()];
        frame.get(bytes);
        return Optional.of(new Preview(format == 2 ? "png" : "jpg", bytes));
    }

    /** @return the images {@code /history} lists for the run, in node order; empty while it has not finished */
    static List<Output> outputsOf(String history, String promptId) {
        JSONObject run = new JSONObject(history).optJSONObject(promptId);
        List<Output> out = new ArrayList<>();
        if (run == null) return out;
        JSONObject outputs = run.optJSONObject("outputs");
        if (outputs == null) return out;
        List<String> nodes = new ArrayList<>(outputs.keySet());
        nodes.sort((a, b) -> {
            try {
                return Integer.compare(Integer.parseInt(a), Integer.parseInt(b));
            } catch (NumberFormatException e) {
                return a.compareTo(b);
            }
        });
        for (String node : nodes) {
            JSONArray images = outputs.getJSONObject(node).optJSONArray("images");
            if (images == null) continue;
            for (int i = 0; i < images.length(); i++) {
                JSONObject im = images.getJSONObject(i);
                if (!"output".equals(im.optString("type", "output"))) continue;
                out.add(new Output(im.getString("filename"), im.optString("subfolder", ""), im.optString("type", "output")));
            }
        }
        return out;
    }

    /** @return why {@code /history} says the run failed, or {@code null} */
    private static String failureOf(String history, String promptId) {
        JSONObject run = new JSONObject(history).optJSONObject(promptId);
        if (run == null) return null;
        JSONObject status = run.optJSONObject("status");
        if (status == null || !"error".equals(status.optString("status_str"))) return null;
        JSONArray messages = status.optJSONArray("messages");
        if (messages != null) {
            for (int i = 0; i < messages.length(); i++) {
                JSONArray m = messages.optJSONArray(i);
                if (m != null && "execution_error".equals(m.optString(0))) {
                    JSONObject d = m.optJSONObject(1);
                    if (d != null) return d.optString("exception_type") + ": " + d.optString("exception_message");
                }
            }
        }
        return "the run ended in an error";
    }

    /** @return whether a value is an existing local image file, which the server has to be sent first */
    private static boolean isLocalImage(String v) {
        if (v == null || !v.startsWith("/")) return false;
        String lower = v.toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp"))) {
            return false;
        }
        return Files.isRegularFile(Path.of(v));
    }

    /** @return the run's id as part of a file name */
    private static String shortId(String promptId) {
        return promptId.replaceAll("[^A-Za-z0-9-]", "");
    }

    private static String safeName(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
