package com.scivicslab.chatui.core.options;

import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.annotations.QuarkusMain;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;

/**
 * Starts quarkus-chat-ui, after making sure that what was written on the command line and in the YAML file can be used:
 * a mistake there stops the start with one line that says what it is, before anything is opened.
 */
@QuarkusMain
public class ChatUiMain {

    public static void main(String... args) {
        Optional<String> problem = problem(System.getProperties().stringPropertyNames(), configFile());
        if (problem.isPresent()) {
            System.err.println("quarkus-chat-ui does not start: " + problem.get());
            System.exit(1);
        }
        Quarkus.run(args);
    }

    /** @return the value of {@code chat-ui.config}, from the command line or the environment; {@code null} when unset */
    private static String configFile() {
        String file = System.getProperty(StartupOptions.CONFIG_FILE);
        return file != null ? file : System.getenv("CHAT_UI_CONFIG");
    }

    /**
     * @param commandLine the names written with {@code -D}
     * @param configFile  the value of {@code chat-ui.config}, or {@code null}
     * @return what makes a start impossible, or empty when nothing does
     */
    static Optional<String> problem(Collection<String> commandLine, String configFile) {
        Optional<String> unknown = unknown(commandLine.stream()
                .filter(name -> !name.equals(StartupOptions.CONFIG_FILE)).toList(), "on the command line");
        if (unknown.isPresent() || configFile == null || configFile.isBlank()) return unknown;
        Path file = Path.of(configFile.strip());
        if (!Files.isRegularFile(file)) {
            return Optional.of("the file of " + StartupOptions.CONFIG_FILE + " is not there: " + file.toAbsolutePath());
        }
        Set<String> names;
        try {
            names = StartupOptionSources.yaml(file).getPropertyNames();
        } catch (IOException | RuntimeException e) {
            return Optional.of(file.toAbsolutePath() + " cannot be read as YAML: " + e.getMessage());
        }
        // A key with dots in it is one key to YAML, not a path of keys, so its value would reach no option.
        var flat = names.stream().filter(name -> name.startsWith("\"")).sorted().toList();
        if (!flat.isEmpty()) {
            return Optional.of("in " + file.toAbsolutePath() + ", write one nested key for each part of the name between"
                    + " the dots instead of: " + String.join(", ", flat).replace("\"", ""));
        }
        return unknown(names, "in " + file.toAbsolutePath());
    }

    private static Optional<String> unknown(Collection<String> written, String where) {
        var names = StartupOptions.unknownNames(written);
        return names.isEmpty() ? Optional.empty()
                : Optional.of("no such option " + where + ": " + String.join(", ", names)
                        + " (README.md lists the options)");
    }
}
