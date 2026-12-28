package com.scivicslab.chatui.openaicompat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.scivicslab.chatui.core.provider.OneOffRequest;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Which model answers a one-off request that names none ({@code ProjectDefaultAndHelperModel_261228_oo01}). */
class OneOffModelTest {

    private HttpServer server;
    private String url;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", ex -> {
            byte[] out = "{\"data\":[{\"id\":\"first\"},{\"id\":\"second\"}]}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void theConfiguredModelIsUsedWhenAServerOffersIt() {
        assertEquals("second", new OpenAiCompatProvider(List.of(url), "second").prepareOneOff(OneOffRequest.waitedFor("x")).model());
    }

    @Test
    void aConfiguredModelNoServerOffersGivesWayToOneThatIsOffered() {
        assertEquals("first", new OpenAiCompatProvider(List.of(url), "gone").prepareOneOff(OneOffRequest.waitedFor("x")).model());
    }

    @Test
    void aConfiguredNameAloneIsNoModelWhenNoServerAnswers() {
        server.stop(0);
        assertNull(new OpenAiCompatProvider(List.of(url), "second").prepareOneOff(OneOffRequest.waitedFor("x")));
    }

    @Test
    void aServerThatWasSeenOnceStaysTheChoiceWhileItIsAway() {
        OpenAiCompatProvider provider = new OpenAiCompatProvider(List.of(url), "second");
        assertNotNull(provider.prepareOneOff(OneOffRequest.waitedFor("x")));
        server.stop(0);
        assertEquals("second", provider.prepareOneOff(OneOffRequest.waitedFor("x")).model());
    }
}
