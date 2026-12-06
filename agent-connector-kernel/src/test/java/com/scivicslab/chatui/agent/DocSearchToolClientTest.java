package com.scivicslab.chatui.agent;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * DocSearchTool holds no HTTP client and resolves its base URL on first use, not when the class is initialized, so a native
 * image built with Quarkus (which initializes application classes at build time) holds neither in its image heap
 * (tasks/todo.md, stage 12). Each request is sent on a client made and closed for it.
 */
class DocSearchToolClientTest {

    @Test
    void aRequestIsAnsweredByAClientMadeForIt() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/x", exchange -> {
            byte[] body = "[]".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/x")).GET().build();
            assertEquals("[]", DocSearchTool.send(request).body());
            assertEquals("[]", DocSearchTool.send(request).body());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theBaseUrlIsResolvedOnceAndKept() {
        String first = DocSearchTool.baseUrl();
        assertSame(first, DocSearchTool.baseUrl());
    }
}
