package com.scivicslab.chatui.comfyui;

import com.scivicslab.chatui.plugin.GraphTemplate;
import com.scivicslab.chatui.plugin.ImageProgress;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ComfyUiBackend} against an in-process stand-in for ComfyUI's HTTP API ({@code ImageBackendComfyUi_261223_oo01}).
 */
class ComfyUiBackendTest {

    /** A 1×1 png. */
    static final byte[] PNG = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==");

    @TempDir Path dir;
    HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    static String graph(String name) throws Exception {
        try (InputStream in = ComfyUiBackendTest.class.getResourceAsStream("/graphs/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void theTemplateIsFilledAsJsonWithTheSeedAsANumber() throws Exception {
        String filled = GraphTemplate.fill(graph("flux-schnell.json"),
                Map.of("prompt", "a \"red\" bicycle\non a wall", "seed", "42"));
        JSONObject g = new JSONObject(filled);
        assertEquals("a \"red\" bicycle\non a wall", g.getJSONObject("2").getJSONObject("inputs").getString("text"));
        assertEquals(42, g.getJSONObject("5").getJSONObject("inputs").get("seed"));
    }

    @Test
    void aPlaceholderWithoutAValueIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> GraphTemplate.fill("{\"a\": \"{{prompt}}\"}", Map.of()));
        assertTrue(e.getMessage().contains("{{prompt}}"), e.getMessage());
    }

    @Test
    void thePromptBodyCarriesTheGraphAndTheClient() {
        JSONObject body = new JSONObject(ComfyUiBackend.promptBody("{\"1\": {\"class_type\": \"X\", \"inputs\": {}}}", "c1"));
        assertEquals("c1", body.getString("client_id"));
        assertEquals("X", body.getJSONObject("prompt").getJSONObject("1").getString("class_type"));
    }

    @Test
    void aProgressMessageOfThisPromptIsRead() {
        String msg = "{\"type\": \"progress\", \"data\": {\"value\": 2, \"max\": 4, \"prompt_id\": \"p1\", \"node\": \"5\"}}";
        Optional<ImageProgress> p = ComfyUiBackend.progressOf(msg, "p1", "/x/preview.jpg");
        assertTrue(p.isPresent());
        assertEquals(new ImageProgress(2, 4, "/x/preview.jpg"), p.get());
        assertTrue(ComfyUiBackend.progressOf(msg, "other", null).isEmpty(), "another prompt's progress is not ours");
        assertTrue(ComfyUiBackend.progressOf("{\"type\": \"status\", \"data\": {}}", "p1", null).isEmpty());
    }

    @Test
    void theEndOfThisPromptIsRecognised() {
        assertTrue(ComfyUiBackend.isEnd("{\"type\": \"executing\", \"data\": {\"node\": null, \"prompt_id\": \"p1\"}}", "p1"));
        assertFalse(ComfyUiBackend.isEnd("{\"type\": \"executing\", \"data\": {\"node\": \"5\", \"prompt_id\": \"p1\"}}", "p1"));
        assertFalse(ComfyUiBackend.isEnd("{\"type\": \"executing\", \"data\": {\"node\": null, \"prompt_id\": \"p2\"}}", "p1"));
    }

    @Test
    void aBinaryPreviewFrameGivesItsImage() {
        ByteBuffer frame = ByteBuffer.allocate(8 + 3);
        frame.putInt(1).putInt(1).put(new byte[] {7, 8, 9}).flip();
        ComfyUiBackend.Preview p = ComfyUiBackend.previewOf(frame).orElseThrow();
        assertEquals("jpg", p.extension());
        assertArrayEquals(new byte[] {7, 8, 9}, p.bytes());
        ByteBuffer other = ByteBuffer.allocate(8).putInt(2).putInt(0).flip();
        assertTrue(ComfyUiBackend.previewOf(other).isEmpty(), "only event 1 is a preview");
    }

    @Test
    void theOutputsOfAFinishedPromptAreListed() {
        String history = """
                {"p1": {"status": {"status_str": "success", "completed": true},
                        "outputs": {"7": {"images": [{"filename": "chat-ui_00001_.png", "subfolder": "", "type": "output"}]}}}}
                """;
        List<ComfyUiBackend.Output> out = ComfyUiBackend.outputsOf(history, "p1");
        assertEquals(List.of(new ComfyUiBackend.Output("chat-ui_00001_.png", "", "output")), out);
        assertTrue(ComfyUiBackend.outputsOf("{}", "p1").isEmpty(), "not finished yet");
    }

    /**
     * The whole round: the input image is uploaded and its name put into the graph, the graph is sent, the history is
     * read, and the output is fetched and saved. The stand-in has no WebSocket, so the run learns the end from the
     * history alone.
     */
    @Test
    void aGraphRunsToASavedImage() throws Exception {
        List<String> prompts = Collections.synchronizedList(new ArrayList<>());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/upload/image", ex -> {
            ex.getRequestBody().readAllBytes();
            reply(ex, 200, "{\"name\": \"uploaded-a.png\", \"subfolder\": \"\", \"type\": \"input\"}".getBytes());
        });
        server.createContext("/prompt", ex -> {
            prompts.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(ex, 200, "{\"prompt_id\": \"p1\", \"number\": 0}".getBytes());
        });
        server.createContext("/history/p1", ex -> reply(ex, 200, """
                {"p1": {"status": {"status_str": "success", "completed": true},
                        "outputs": {"7": {"images": [{"filename": "chat-ui_00001_.png", "subfolder": "", "type": "output"}]}}}}
                """.getBytes()));
        server.createContext("/view", ex -> reply(ex, 200, PNG));
        server.createContext("/ws", ex -> reply(ex, 404, new byte[0]));
        server.start();

        Path input = dir.resolve("a.png");
        Files.write(input, PNG);
        ComfyUiBackend backend = new ComfyUiBackend(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
        Path out = dir.resolve("out");
        List<ImageProgress> seen = new ArrayList<>();
        List<Path> made = backend.generate(graph("img2img-flux-schnell.json"),
                Map.of("prompt", "make it blue", "image", input.toString()), out, seen::add);

        assertEquals(1, made.size());
        assertTrue(made.get(0).isAbsolute());
        assertTrue(made.get(0).startsWith(out));
        assertArrayEquals(PNG, Files.readAllBytes(made.get(0)));
        assertEquals(1, prompts.size());
        JSONObject sent = new JSONObject(prompts.get(0)).getJSONObject("prompt");
        assertEquals("uploaded-a.png", sent.getJSONObject("8").getJSONObject("inputs").getString("image"));
        assertEquals("make it blue", sent.getJSONObject("2").getJSONObject("inputs").getString("text"));
        assertInstanceOf(Number.class, sent.getJSONObject("5").getJSONObject("inputs").get("seed"),
                "a seed is chosen when none is given");
    }

    @Test
    void aFailedPromptIsAnError() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/prompt", ex -> {
            ex.getRequestBody().readAllBytes();
            reply(ex, 400, "{\"error\": {\"message\": \"Prompt outputs failed validation\"}}".getBytes());
        });
        server.start();
        ComfyUiBackend backend = new ComfyUiBackend(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
        Exception e = assertThrows(Exception.class, () -> backend.generate(graph("flux-schnell.json"),
                Map.of("prompt", "x"), dir.resolve("out"), p -> { }));
        assertTrue(e.getMessage().contains("failed validation"), e.getMessage());
    }

    @Test
    void thePluginAddsABackendOnlyWhenTheUrlIsSet() {
        assertTrue(ComfyUiPlugin.backendsFor(null).isEmpty());
        assertTrue(ComfyUiPlugin.backendsFor(" ").isEmpty());
        assertEquals("comfyui", ComfyUiPlugin.backendsFor("http://192.168.5.19:8188").get(0).id());

        // The URL comes from the start-up options, which the body reads from the command line, environment or YAML file.
        ComfyUiPlugin plugin = new ComfyUiPlugin();
        assertTrue(plugin.imageBackends().isEmpty());
        plugin.configure(name -> "chat-ui.comfyui.url".equals(name)
                ? java.util.Optional.of("http://192.168.5.19:8188") : java.util.Optional.empty());
        assertEquals("comfyui", plugin.imageBackends().get(0).id());
    }

    private static void reply(com.sun.net.httpserver.HttpExchange ex, int code, byte[] body) throws java.io.IOException {
        ex.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (var os = ex.getResponseBody()) { os.write(body); }
        }
        ex.close();
    }

    @SuppressWarnings("unused")
    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (byte[] p : parts) b.writeBytes(p);
        return b.toByteArray();
    }
}
