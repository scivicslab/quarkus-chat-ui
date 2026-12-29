package com.scivicslab.chatui.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A cancel that arrives while a Codex turn is being started is not lost (the turn is stopped), and an event of an older
 * process or turn never ends a later one.
 */
class CodexCancelWindowTest {

    @Test
    void aCancelWhileTheRunStartsIsNotLost(@TempDir Path dir) throws Exception {
        Path fake = dir.resolve("fake-codex");
        // Answers nothing, and ends when its standard input closes, as Codex does.
        Files.writeString(fake, "#!/bin/sh\nexec cat >/dev/null\n");
        assertTrue(fake.toFile().setExecutable(true));
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 1, "sonnet", null, dir);
        for (int round = 0; round < 200; round++) {
            CodexProvider provider = new CodexProvider(settings, "project", "chat" + round, dir, List.of(fake.toString()));
            CountDownLatch began = new CountDownLatch(1);
            provider.startBegan = began::countDown;
            List<ChatEvent> events = new CopyOnWriteArrayList<>();
            CompletableFuture<Void> turn = CompletableFuture.runAsync(
                    () -> provider.sendPrompt("hello", null, events::add, ProviderContext.simple(null)),
                    command -> Thread.ofVirtual().start(command));
            assertTrue(began.await(10, TimeUnit.SECONDS));   // the turn's start has begun: a cancel now comes during it
            if (round % 4 != 0) Thread.sleep(java.time.Duration.ofNanos((round % 4) * 700_000L));
            provider.cancel();
            try {
                turn.get(15, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException hung) {
                throw new AssertionError("round " + round + ": the cancel was lost, the run went on");
            }
            assertFalse(provider.processAlive(), "round " + round + ": the process still runs");
            assertTrue(events.stream().noneMatch(e -> "error".equals(e.type())), "round " + round + ": " + events);
        }
    }

    @Test
    void onlyTheRunningTurnOfTheLatestProcessIsHeard() throws Exception {
        CodexProvider.CodexState state = new CodexProvider.CodexState();
        state.runId = 2;
        state.openThread = "t";
        state.beginTurn();
        state.receive(2, delta("old", "of an earlier turn"));
        state.receive(2, json("{'method':'turn/started','params':{'threadId':'t','turn':{'id':'new'}}}"));
        state.receive(1, delta("new", "of process 1"));
        state.receive(2, delta("old", "late"));
        state.receive(2, json("{'method':'turn/completed','params':{'threadId':'t','turn':{'id':'old','status':'completed'}}}"));
        state.closed(1);
        state.receive(2, delta("new", "heard"));
        assertEquals("heard", state.events.pollNow().content());
        assertTrue(state.events.isEmpty());
        assertTrue(state.inTurn(), "neither the old turn's end nor the old process's ended this one");
    }

    private static JsonNode delta(String turn, String text) throws Exception {
        return json("{'method':'item/agentMessage/delta','params':{'threadId':'t','turnId':'" + turn
                + "','itemId':'m','delta':'" + text + "'}}");
    }

    private static JsonNode json(String singleQuoted) throws Exception {
        return new ObjectMapper().readTree(singleQuoted.replace('\'', '"'));
    }
}
