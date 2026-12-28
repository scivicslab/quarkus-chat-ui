package com.scivicslab.chatui.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** One question to {@code claude -p} outside any conversation, against a script in the CLI's place. */
class ClaudeOneOffTest {

    private static Path script(Path dir, String body) throws Exception {
        Path script = Files.writeString(dir.resolve("fake-claude"), "#!/bin/bash\n" + body);
        assertTrue(script.toFile().setExecutable(true));
        return script;
    }

    @Test
    void theQuestionGoesInWhole_andTheAnswerComesBack(@TempDir Path dir) throws Exception {
        // Longer than a pipe holds, so an exchange over pipes with nobody reading would hang.
        String prompt = "訳してください\n" + "x".repeat(300_000);
        Path script = script(dir, "printf '%s\\n' \"$@\" > '" + dir.resolve("args") + "'\necho a warning >&2\ncat\necho\n");
        ClaudeOneOff oneOff = new ClaudeOneOff(script.toString(), dir.resolve("work"));

        assertEquals(prompt, oneOff.ask("haiku", prompt));
        String args = Files.readString(dir.resolve("args"));
        assertTrue(args.contains("--model\nhaiku\n"), args);
        assertTrue(args.contains("--no-session-persistence\n--tools\n\n"), args);
    }

    @Test
    void aProcessThatFailsOrCannotStartGivesNoAnswer(@TempDir Path dir) throws Exception {
        Path script = script(dir, "echo not logged in\nexit 1\n");
        assertNull(new ClaudeOneOff(script.toString(), dir).ask("haiku", "hello"));
        assertNull(new ClaudeOneOff(dir.resolve("none").toString(), dir).ask("haiku", "hello"));
    }
}
