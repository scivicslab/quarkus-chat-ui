package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.core.provider.ProviderContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The model, effort, thread id and developer instructions of a Codex conversation belong to its owner: any thread writes and reads them by messages. */
class CodexSettingsOwnerTest {

    private static CodexProvider provider(Path dir) throws Exception {
        Path fake = dir.resolve("unused");
        Files.writeString(fake, "#!/bin/sh\nexit 0\n");
        fake.toFile().setExecutable(true);
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 1, "sonnet", null, dir);
        return new CodexProvider(settings, "project", "chat", dir, List.of(fake.toString()));
    }

    @Test
    void aWriteFromAnotherThreadIsReadByTheNextTurnAndByTheModelShownToAPage(@TempDir Path dir) throws Exception {
        FakeCodex fake = new FakeCodex(dir);
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 1, "sonnet", null, dir);
        CodexProvider provider = new CodexProvider(settings, "project", "chat", dir, List.of(fake.write().toString()));
        CompletableFuture.runAsync(() -> {
            provider.setModel("gpt-6-luna");
            provider.handleCommand("/effort low");
            provider.setSystemMessage("be brief");
        }, command -> Thread.ofVirtual().start(command)).get(5, TimeUnit.SECONDS);

        assertEquals("gpt-6-luna", provider.getCurrentModel());
        provider.sendPrompt("hello", null, event -> { }, ProviderContext.simple(null));
        assertEquals("gpt-6-luna", fake.received("turn/start").get(0).path("model").asText());
        assertEquals("low", fake.received("turn/start").get(0).path("effort").asText());
        assertEquals("be brief", fake.received("thread/start").get(0).path("developerInstructions").asText());
        provider.cancel();
    }

    @Test
    void manyThreadsWritingTheModelNeverShowAPageAnythingButAWrittenValue(@TempDir Path dir) throws Exception {
        CodexProvider provider = provider(dir);
        CompletableFuture<Void> writers = CompletableFuture.allOf(
                CompletableFuture.runAsync(() -> { for (int i = 0; i < 300; i++) provider.setModel("a" + i); },
                        command -> Thread.ofVirtual().start(command)),
                CompletableFuture.runAsync(() -> { for (int i = 0; i < 300; i++) provider.setModel("b" + i); },
                        command -> Thread.ofVirtual().start(command)));
        for (int i = 0; i < 300; i++) {
            String shown = provider.getCurrentModel();
            assertTrue(shown == null || shown.matches("[ab]\\d+"), "a page saw " + shown);
        }
        writers.get(10, TimeUnit.SECONDS);
    }
}
