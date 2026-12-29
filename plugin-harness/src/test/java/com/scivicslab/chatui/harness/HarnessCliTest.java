package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A CLI that is not installed is told with what to do ({@code MissingCliError_261229_oo01}). */
class HarnessCliTest {

    @Test
    void aCommandIsThereWhenAnExecutableFileOfThePathHasItsName(@TempDir Path dir) throws Exception {
        Path empty = Files.createDirectory(dir.resolve("empty"));
        Path bin = Files.createDirectory(dir.resolve("bin"));
        String path = empty + ":" + bin;
        assertNotNull(HarnessCli.CODEX.missing("codex", path));
        assertNotNull(HarnessCli.CODEX.missing("codex", null));
        Path codex = Files.writeString(bin.resolve("codex"), "#!/bin/sh\n");
        assertNotNull(HarnessCli.CODEX.missing("codex", path), "a file that cannot be run is no command");
        assertTrue(codex.toFile().setExecutable(true));
        assertNull(HarnessCli.CODEX.missing("codex", path));
        assertNull(HarnessCli.CODEX.missing(codex.toString(), null), "a command given as a path is looked for there");
        Files.createDirectory(empty.resolve("claude"));
        assertNotNull(HarnessCli.CLAUDE.missing("claude", path), "a directory is no command");
    }

    @Test
    void theTextNamesTheCommandTheMachineAndTheLogin() throws Exception {
        String host = InetAddress.getLocalHost().getHostName();
        var claude = HarnessCli.CLAUDE.missing("claude", "");
        assertEquals("Claude Code CLI is not installed", claude.title());
        assertEquals("The command \"claude\" was not found in the PATH of quarkus-chat-ui on " + host
                + ". Install Claude Code CLI on that machine, start \"claude\" and run \"/login\", and try again.", claude.detail());
        var codex = HarnessCli.CODEX.missing("codex", "");
        assertEquals("Codex CLI is not installed. The command \"codex\" was not found in the PATH of quarkus-chat-ui on " + host
                + ". Install Codex CLI on that machine, run \"codex login\", and try again.", codex.getMessage());
    }

    @Test
    void aPromptToAMissingCodexShowsADialogAndFailsWithTheSameText(@TempDir Path dir) {
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 1, "sonnet", null, dir);
        CodexProvider provider = new CodexProvider(settings, "p", "c", dir, List.of("no-such-codex"));
        List<ChatEvent> events = new CopyOnWriteArrayList<>();
        provider.sendPrompt("hello", null, events::add, ProviderContext.simple(null));
        assertEquals("dialog", events.get(0).type());
        assertEquals("Codex CLI is not installed", events.get(0).title());
        List<ChatEvent> errors = events.stream().filter(e -> "error".equals(e.type())).toList();
        assertEquals(List.of(events.get(0).title() + ". " + events.get(0).content()),
                errors.stream().map(ChatEvent::content).toList());
    }
}
