package com.scivicslab.chatui.audittrail;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.scivicslab.chatui.dictation.DictationClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import jakarta.ws.rs.core.Response;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** What {@code mic.js} is told, against stand-in servers inside this JVM. */
class DictationResourceTest {

    private static final byte[] WAV = {'R', 'I', 'F', 'F', 0, (byte) 0xff, 13, 10, (byte) 0x80};
    private static final String BROKER_QUEUES = "[{\"name\":\"chat-some-model\"},{\"name\":\"dictation-whisper\"}]";
    private static final String NOWHERE = "http://127.0.0.1:1";

    private final List<HttpServer> started = new ArrayList<>();

    /** What the last POST carried. */
    private String path;
    private String type;
    private byte[] body;

    @AfterEach
    void stop() {
        started.forEach(s -> s.stop(0));
    }

    private static void answer(HttpExchange x, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
        x.close();
    }

    /** A server that answers {@code GET /queues} and any POST as told; returns its base URL. */
    private String server(int queuesStatus, String queues, int postStatus, String post) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        s.createContext("/", x -> {
            if (x.getRequestMethod().equals("GET")) {
                answer(x, x.getRequestURI().getPath().equals("/queues") ? queuesStatus : 404, queues);
                return;
            }
            path = x.getRequestURI().getPath();
            type = x.getRequestHeaders().getFirst("Content-Type");
            body = x.getRequestBody().readAllBytes();
            answer(x, postStatus, post);
        });
        s.start();
        started.add(s);
        return "http://127.0.0.1:" + s.getAddress().getPort();
    }

    private String broker(int postStatus, String post) throws IOException {
        return server(200, BROKER_QUEUES, postStatus, post);
    }

    private static DictationResource resource(String... servers) {
        DictationResource r = new DictationResource();
        r.servers = List.of(servers);
        return r;
    }

    private static boolean available(String... servers) {
        return resource(servers).available().get("available");
    }

    @Test
    void returnsTheTextAndPassesTheRecordingUnchanged() throws IOException {
        Response r = resource(broker(200, "{\"text\":\" この class の使い方 \"}") + "/").recognize(WAV);

        assertEquals(200, r.getStatus());
        assertEquals(Map.of("text", "この class の使い方"), r.getEntity());
        assertEquals("/queue/dictation-whisper", path);
        assertEquals("audio/wav", type);
        assertArrayEquals(WAV, body);
    }

    @Test
    void returnsAnEmptyTextWhenNobodySpeaks() throws IOException {
        assertEquals(Map.of("text", ""), resource(broker(200, "{\"text\":\"\"}")).recognize(WAV).getEntity());
    }

    @Test
    void findsTheBrokerAmongSeveralServers() throws IOException {
        String llm = server(404, "{\"detail\":\"Not Found\"}", 200, "{\"text\":\"wrong server\"}");
        String broker = broker(200, "{\"text\":\"right\"}");

        assertEquals(Map.of("text", "right"), resource(NOWHERE, llm, broker).recognize(WAV).getEntity());
    }

    @Test
    void aServerThatIsNotABrokerIsNeverSentARecording() throws IOException {
        String llm = server(404, "{\"detail\":\"Not Found\"}", 200, "{\"text\":\"wrong server\"}");

        assertEquals(502, resource(llm).recognize(WAV).getStatus());
        assertNull(body);
    }

    @Test
    void answers502WhenTheBrokerGivesNoText() throws IOException {
        assertEquals(502, resource(broker(422, "{\"detail\":\"not a WAV file\"}")).recognize(WAV).getStatus());
        assertEquals(502, resource(broker(200, "{}")).recognize(WAV).getStatus());
        assertEquals(502, resource(broker(200, "<html>")).recognize(WAV).getStatus());
        assertEquals(502, resource(NOWHERE).recognize(WAV).getStatus());
    }

    @Test
    void refusesARecordingTheServerWouldRefuse() {
        assertEquals(400, resource(NOWHERE).recognize(null).getStatus());
        assertEquals(400, resource(NOWHERE).recognize(new byte[0]).getStatus());
        assertEquals(413, resource(NOWHERE).recognize(new byte[DictationClient.MAX_BYTES + 1]).getStatus());
    }

    @Test
    void isUnavailableOnlyWhenEveryServerAnswersThatItHasNoSuchQueue() throws IOException {
        String llm = server(404, "{\"detail\":\"Not Found\"}", 404, "");
        String page = server(200, "<html>", 404, "");
        String brokerWithout = server(200, "[{\"name\":\"chat-some-model\"}]", 404, "");

        assertEquals(false, available(llm, page, brokerWithout));
        assertEquals(true, available(llm, broker(200, "{}")));
        assertEquals(true, available(NOWHERE));
        assertEquals(true, available(server(503, "", 503, "")));
    }
}
