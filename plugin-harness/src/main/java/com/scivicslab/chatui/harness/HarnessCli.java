package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.plugin.ProviderUnavailableException;

import java.io.File;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/**
 * The CLIs this plugin runs, and whether they are installed ({@code MissingCliError_261229_oo01}). chat-ui installs
 * neither: a CLI that is not there is reported, with what the person has to do.
 */
enum HarnessCli {

    CLAUDE("claude", "Claude Code CLI", "start \"claude\" and run \"/login\""),
    CODEX("codex", "Codex CLI", "run \"codex login\"");

    private final String command;
    private final String productName;
    private final String login;

    HarnessCli(String command, String productName, String login) {
        this.command = command;
        this.productName = productName;
        this.login = login;
    }

    String command() { return command; }

    /** @throws ProviderUnavailableException when the CLI's command is not in this process's PATH */
    void requireInstalled() {
        ProviderUnavailableException missing = missing(command, System.getenv("PATH"));
        if (missing != null) throw missing;
    }

    /**
     * @param started the command that is started, which a test replaces: a name looked for in {@code path}, or a path
     * @return what to tell when {@code started} is not there, or {@code null} when it is
     */
    ProviderUnavailableException missing(String started, String path) {
        if (found(started, path)) return null;
        return new ProviderUnavailableException(productName + " is not installed",
                "The command \"" + started + "\" was not found in the PATH of quarkus-chat-ui on " + host() + ". Install "
                        + productName + " on that machine, " + login + ", and try again.");
    }

    private static boolean found(String command, String path) {
        if (command.contains("/")) return executable(Path.of(command));
        if (path == null) return false;
        for (String directory : path.split(File.pathSeparator)) {
            try {
                if (executable(Path.of(directory, command))) return true;
            } catch (InvalidPathException e) {
                // An entry that is no path holds no command.
            }
        }
        return false;
    }

    private static boolean executable(Path file) {
        return Files.isRegularFile(file) && Files.isExecutable(file);
    }

    private static String host() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "this machine";
        }
    }
}
