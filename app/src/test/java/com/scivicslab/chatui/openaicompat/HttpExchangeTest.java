package com.scivicslab.chatui.openaicompat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.scivicslab.chatui.core.provider.CancelScope;
import com.scivicslab.chatui.openaicompat.client.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What {@link HttpExchange} promises: a plain send answers, a cancel ends a request that waits, a cancelled scope sends nothing. */
class HttpExchangeTest {

    /** A scope the test cancels by hand. */
    private static final class TestScope implements CancelScope {
        private final List<Runnable> cancellers = new ArrayList<>();
        private boolean cancelled;

        @Override public synchronized Registration register(Runnable canceller) {
            if (cancelled) return null;
            cancellers.add(canceller);
            return () -> { synchronized (this) { cancellers.remove(canceller); } };
        }

        @Override public synchronized boolean isCancelled() { return cancelled; }

        void cancel() {
            List<Runnable> toRun;
            synchronized (this) {
                cancelled = true;
                toRun = new ArrayList<>(cancellers);
            }
            toRun.forEach(Runnable::run);
        }
    }

    private HttpServer server;
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", exchange -> {
            byte[] body = "hello".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/hang", exchange -> {
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    private HttpRequest request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path)).GET().build();
    }

    @Test
    void aPlainSendAnswers() throws Exception {
        HttpExchange exchange = HttpExchange.begin(CancelScope.NEVER);
        try {
            HttpResponse<String> response = exchange.send(client, request("/ok"), HttpResponse.BodyHandlers.ofString());
            assertEquals("hello", response.body());
            assertFalse(exchange.stopped());
        } finally {
            exchange.close();
        }
    }

    @Test
    void aCancelEndsARequestThatWaitsForTheServer() throws Exception {
        TestScope scope = new TestScope();
        HttpExchange exchange = HttpExchange.begin(scope);
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                // the test ends
            }
            scope.cancel();
        });
        long start = System.nanoTime();
        try {
            try {
                exchange.send(client, request("/hang"), HttpResponse.BodyHandlers.ofString());
                org.junit.jupiter.api.Assertions.fail("the send returned an answer although it was cancelled");
            } catch (IOException | InterruptedException expected) {
                // the JDK reports the interrupt the cancel made as one of these; either is the end of the request
            }
            Thread.interrupted();
            assertTrue(exchange.stopped(), "the exchange says it was stopped");
            assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 5, "it ended at the cancel, not when the server answered");
        } finally {
            exchange.close();
        }
    }

    @Test
    void aCancelledScopeSendsNothing() {
        TestScope scope = new TestScope();
        scope.cancel();
        assertNull(HttpExchange.begin(scope));
    }
}
