package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.kernel.BlockingJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
    void aWriteFromAnotherThreadIsReadByTheNextCommandAndByTheModelShownToAPage(@TempDir Path dir) throws Exception {
        CodexProvider provider = provider(dir);
        BlockingJob.start("test-writer", () -> {
            provider.setModel("gpt-6-luna");
            provider.handleCommand("/effort low");
            provider.setSystemMessage("be brief");
            return null;
        }, null).result().get(5, TimeUnit.SECONDS);

        assertEquals("gpt-6-luna", provider.getCurrentModel());
        List<String> command = provider.buildCommand();
        assertEquals("gpt-6-luna", command.get(command.indexOf("-m") + 1));
        assertTrue(command.contains("model_reasoning_effort=\"low\""));
        assertTrue(String.join(" ", command).contains("be brief"), "the developer instructions are in the command: " + command);
    }

    @Test
    void manyThreadsWritingTheModelNeverShowAPageAnythingButAWrittenValue(@TempDir Path dir) throws Exception {
        CodexProvider provider = provider(dir);
        BlockingJob<Void> a = BlockingJob.start("test-writer-a", () -> {
            for (int i = 0; i < 300; i++) provider.setModel("a" + i);
            return null;
        }, null);
        BlockingJob<Void> b = BlockingJob.start("test-writer-b", () -> {
            for (int i = 0; i < 300; i++) provider.setModel("b" + i);
            return null;
        }, null);
        for (int i = 0; i < 300; i++) {
            String shown = provider.getCurrentModel();
            assertTrue(shown == null || shown.matches("[ab]\\d+"), "a page saw " + shown);
        }
        a.result().get(10, TimeUnit.SECONDS);
        b.result().get(10, TimeUnit.SECONDS);
    }
}
