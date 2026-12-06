package com.scivicslab.chatui.openaicompat;

import com.scivicslab.chatui.testing.Waits;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** A thread interrupted while it waits for a model or tool request closes that request's connection (a shutdown or a timeout does this). */
class InterruptClosesTheRequestTest {

    @Test
    void anInterruptedToolCallClosesItsConnection() throws Exception {
        try (DisconnectDetectingServer server = new DisconnectDetectingServer(DisconnectDetectingServer.Mode.HOLD)) {
            McpToolClient mcp = new McpToolClient(server.url() + "/mcp", "project1/chat-01");
            java.util.concurrent.atomic.AtomicReference<Thread> caller = new java.util.concurrent.atomic.AtomicReference<>();
            CompletableFuture<McpToolClient.Result> call = DisconnectDetectingServer.apart(() -> {
                caller.set(Thread.currentThread());
                return mcp.callTool("slow", "{}");
            });
            Waits.join(server.requestSeen(), 10000, "server.requestSeen()");
            Waits.pause(200);
            long interruptedAt = System.nanoTime();
            caller.get().interrupt();
            long closedAt = Waits.join(server.connectionClosed(), 2000, "server.connectionClosed()");
            System.out.printf("interrupt -> tool connection closed: %.3f s%n", (closedAt - interruptedAt) / 1e9);
            Waits.join(call, 5000, "call");
        }
    }

    @Test
    void anInterruptedModelRequestClosesItsConnection() throws Exception {
        try (DisconnectDetectingServer server = new DisconnectDetectingServer(DisconnectDetectingServer.Mode.HOLD)) {
            OpenAiCompatProvider p = new OpenAiCompatProvider(List.of(server.url()), "m");
            p.getAvailableModels();
            java.util.concurrent.atomic.AtomicReference<Thread> caller = new java.util.concurrent.atomic.AtomicReference<>();
            CompletableFuture<List<ChatEvent>> turn = DisconnectDetectingServer.apart(() -> {
                caller.set(Thread.currentThread());
                List<ChatEvent> events = new ArrayList<>();
                p.sendPrompt("hello", null, events::add, new ProviderContext(null, List.of(), true, () -> {}, null, true));
                return events;
            });
            Waits.join(server.requestSeen(), 10000, "server.requestSeen()");
            Waits.pause(200);
            long interruptedAt = System.nanoTime();
            caller.get().interrupt();
            long closedAt = Waits.join(server.connectionClosed(), 2000, "server.connectionClosed()");
            System.out.printf("interrupt -> model connection closed: %.3f s%n", (closedAt - interruptedAt) / 1e9);
            assertTrue(Waits.join(turn, 5000, "turn").stream().anyMatch(e -> "error".equals(e.type())));
        }
    }
}
