package com.scivicslab.chatui.harness;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * One question to a Claude model outside any conversation ({@code ProjectDefaultAndHelperModel_261228_oo01}): a
 * {@code claude -p} process that keeps no session, has no tools, no settings, no MCP server and no {@code CLAUDE.md}.
 *
 * <p>The question goes in and the answer comes out through files, so the process never waits for a reader and the caller
 * waits for one thing, the end of the process.</p>
 */
final class ClaudeOneOff {

    private static final Logger LOG = Logger.getLogger(ClaudeOneOff.class.getName());

    /** The model asked when the caller names none: the line made for small, frequent work. */
    static final String DEFAULT_MODEL = "haiku";

    /** Replaces the CLI's own system prompt, which describes a coding agent with tools. */
    private static final String SYSTEM_PROMPT =
            "You answer one request. Follow its instructions exactly and output only what it asks for.";

    /** A process that has not ended by then is stopped, so that a hung CLI does not hold its caller for ever. */
    private static final long LIMIT_SECONDS = 300;

    private final String binary;
    private final Path workingDir;

    /**
     * @param binary     the {@code claude} command
     * @param workingDir where the process runs; always the same directory, since the CLI remembers each one it ran in
     */
    ClaudeOneOff(String binary, Path workingDir) {
        this.binary = binary;
        this.workingDir = workingDir;
    }

    /** @return how the process for {@code model} is started; the question is not part of it */
    HarnessLaunch launch(String model) {
        CliConfig config = CliConfig.defaults(model).withWorkingDir(workingDir.toString());
        List<String> command = List.of(binary, "-p", "--output-format", "text",
                "--model", ClaudeModelChoice.parse(model).cliModel(), "--no-session-persistence", "--tools", "",
                "--setting-sources", "", "--strict-mcp-config", "--system-prompt", SYSTEM_PROMPT);
        return new CliProcess(binary, "ANTHROPIC_API_KEY", config).launch(command);
    }

    /** @return the model's answer, or {@code null} when the process failed; the log says how */
    String ask(String model, String prompt) {
        Path files = null;
        Process process = null;
        try {
            Files.createDirectories(workingDir);
            files = Files.createTempDirectory("chat-ui-one-off");   // readable by this user only
            Path in = Files.writeString(files.resolve("in"), prompt);
            Path out = files.resolve("out");
            Path err = files.resolve("err");
            process = launch(model).processBuilder().redirectInput(in.toFile()).redirectOutput(out.toFile())
                    .redirectError(err.toFile()).start();
            if (!process.waitFor(LIMIT_SECONDS, TimeUnit.SECONDS)) {
                LOG.warning("claude -p --model " + model + " did not end in " + LIMIT_SECONDS + " s; stopped");
                return null;
            }
            if (process.exitValue() != 0) {
                LOG.warning("claude -p --model " + model + " ended with " + process.exitValue() + ": "
                        + (Files.readString(err) + " " + Files.readString(out)).strip());
                return null;
            }
            return Files.readString(out).strip();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException e) {
            LOG.warning("claude -p --model " + model + " could not be run: " + e.getMessage());
            return null;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            delete(files);
        }
    }

    private static void delete(Path files) {
        if (files == null) return;
        try {
            for (String name : List.of("in", "out", "err")) Files.deleteIfExists(files.resolve(name));
            Files.deleteIfExists(files);
        } catch (IOException e) {
            LOG.warning("Could not delete " + files + ": " + e.getMessage());
        }
    }
}
