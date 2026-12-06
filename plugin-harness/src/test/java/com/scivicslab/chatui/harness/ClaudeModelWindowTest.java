package com.scivicslab.chatui.harness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.scivicslab.chatui.core.provider.LlmProvider.ModelEntry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The window of a Claude Code conversation is part of its model value: {@code sonnet} and {@code sonnet[1m]} leave the CLI on
 * its 1M window, {@code sonnet[200k]} starts the process with 1M context turned off and asks the CLI for {@code sonnet}. The
 * measurements behind the mapping are in {@link ClaudeModelChoice}.
 */
class ClaudeModelWindowTest {

    @Test
    void theValueIsSplitIntoTheModelTheCliGetsAndTheWindowChosen() {
        assertEquals(new ClaudeModelChoice("sonnet", "sonnet", false), ClaudeModelChoice.parse("sonnet"));
        assertEquals(new ClaudeModelChoice("sonnet[1m]", "sonnet[1m]", false), ClaudeModelChoice.parse("sonnet[1m]"));
        assertEquals(new ClaudeModelChoice("claude-sonnet-5-5", "claude-sonnet-5-5", false), ClaudeModelChoice.parse("claude-sonnet-5-5"));
        assertEquals(new ClaudeModelChoice("sonnet[200k]", "sonnet", true), ClaudeModelChoice.parse("sonnet[200k]"));
        assertEquals(new ClaudeModelChoice("claude-opus-5-5[200K]", "claude-opus-5-5", true), ClaudeModelChoice.parse("claude-opus-5-5[200K]"));
        assertEquals(new ClaudeModelChoice(null, null, false), ClaudeModelChoice.parse(null));
        assertEquals(null, ClaudeModelChoice.parse("[200k]").cliModel(), "a suffix alone names no model");
    }

    @Test
    void aChangeOfModelOrWindowNeedsTheProcessStartedAgain() {
        assertFalse(ClaudeModelChoice.needsRestart("sonnet", "sonnet"));
        assertTrue(ClaudeModelChoice.needsRestart("sonnet", "sonnet[200k]"));
        assertTrue(ClaudeModelChoice.needsRestart("sonnet[200k]", "sonnet"));
        assertTrue(ClaudeModelChoice.needsRestart("sonnet", "opus"));
        assertFalse(ClaudeModelChoice.needsRestart("sonnet[200k]", "sonnet[200K]"));
    }

    @Test
    void theModelListOffersEveryFamilyWithItsWindowInTheLabel() {
        List<ModelEntry> entries = ClaudeModelChoice.entries("claude");
        assertEquals(8, entries.size());
        assertEquals(new ModelEntry("sonnet", "claude", null, "sonnet (1M)"), entries.get(4));
        assertEquals(new ModelEntry("sonnet[200k]", "claude", null, "sonnet (200K)"), entries.get(5));
        assertEquals(List.of("fable", "fable[200k]", "opus", "opus[200k]", "sonnet", "sonnet[200k]", "haiku", "haiku[200k]"),
                entries.stream().map(ModelEntry::name).toList());
    }

    @Test
    void theCommandLineNeverCarriesTheSuffix(@TempDir Path dir) {
        List<String> cmd = new CliProcess("claude", "ANTHROPIC_API_KEY", CliConfig.defaults("sonnet[200k]")).buildCommand();
        assertEquals("sonnet", cmd.get(cmd.indexOf("--model") + 1));
        assertFalse(String.join(" ", cmd).contains("[200k]"));
        List<String> oneM = new CliProcess("claude", "ANTHROPIC_API_KEY", CliConfig.defaults("sonnet[1m]")).buildCommand();
        assertEquals("sonnet[1m]", oneM.get(oneM.indexOf("--model") + 1));
    }

    @Test
    void theEnvironmentTurnsOneMillionOffForTheConversationThatChoseTwoHundredK() {
        CliProcess chosen = new CliProcess("claude", "ANTHROPIC_API_KEY", CliConfig.defaults("sonnet[200k]"));
        HarnessLaunchView a = new HarnessLaunchView(chosen);
        assertEquals("1", a.added.get(ClaudeModelChoice.DISABLE_1M_ENV));
        assertFalse(a.removed.contains(ClaudeModelChoice.DISABLE_1M_ENV));

        CliProcess standard = new CliProcess("claude", "ANTHROPIC_API_KEY", CliConfig.defaults("sonnet"));
        HarnessLaunchView b = new HarnessLaunchView(standard);
        assertFalse(b.added.containsKey(ClaudeModelChoice.DISABLE_1M_ENV));
        assertTrue(b.removed.contains(ClaudeModelChoice.DISABLE_1M_ENV),
                "a variable this program inherited must not decide a conversation's window");
    }

    /** The environment {@link CliProcess#launch} makes for a process's own options. */
    private static final class HarnessLaunchView {
        final java.util.Map<String, String> added;
        final List<String> removed;
        final String model;
        HarnessLaunchView(CliProcess p) {
            List<String> cmd = p.buildCommand();
            var launch = p.launch(cmd);
            added = launch.addedEnv();
            removed = launch.removedEnv();
            model = cmd.get(cmd.indexOf("--model") + 1);
        }
    }

    /**
     * One real process per start: each start is seen as it begins, with the command and environment it is launched with. The
     * fake CLI only reads the prompts; the test ends each turn with the CLI's result itself, so a prompt is sent only once
     * the turn before it has ended, as the conversation does.
     */
    @Test
    void aChangedWindowStartsTheProcessAgainBeforeTheNextPrompt_andNotBefore(@TempDir Path dir) throws Exception {
        Path script = dir.resolve("fake-claude");
        Files.writeString(script, "#!/bin/bash\nwhile read line; do :; done\n");
        assertTrue(script.toFile().setExecutable(true));
        CliProcess process = new CliProcess(script.toString(), "ANTHROPIC_API_KEY",
                CliConfig.defaults("sonnet").withWorkingDir(dir.toString()), new ManualDelays());
        List<HarnessLaunchView> starts = new CopyOnWriteArrayList<>();
        process.startBegan = () -> starts.add(new HarnessLaunchView(process));
        try {
            prompt(process, "one");
            prompt(process, "two");
            assertEquals(1, starts.size(), "the same model keeps the process");

            process.updateConfig(c -> c.withModel("sonnet[200k]"));
            prompt(process, "three");
            prompt(process, "four");
            process.updateConfig(c -> c.withModel("sonnet"));
            prompt(process, "five");
            assertEquals(3, starts.size());
            assertEquals("sonnet", starts.get(0).model);
            assertFalse(starts.get(0).added.containsKey(ClaudeModelChoice.DISABLE_1M_ENV));
            assertEquals("sonnet", starts.get(1).model, "200K: the model without the suffix");
            assertEquals("1", starts.get(1).added.get(ClaudeModelChoice.DISABLE_1M_ENV), "200K: 1M off");
            assertFalse(starts.get(2).added.containsKey(ClaudeModelChoice.DISABLE_1M_ENV), "back to the default window");
        } finally {
            process.cancel();
        }
    }

    /** Sends one prompt to the running fake and ends its turn with the CLI's result. */
    private static void prompt(CliProcess process, String text) {
        TurnRecorder turn = new TurnRecorder();
        process.sendPrompt(text, turn);
        process.routeEvent(StreamEvent.result("s1", 0, 0));
        process.sync();
        assertEquals(List.of(0), turn.statuses(), text);
    }
}
