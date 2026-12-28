package com.scivicslab.chatui.core.options;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The one list of start-up options: where an option may be written, which place counts, and what stops a start. */
class StartupOptionsTest {

    @TempDir
    Path dir;

    /** The configuration a process has with these on its command line and in its environment. */
    private static SmallRyeConfig config(Map<String, String> commandLine, Map<String, String> environment) {
        return new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .withInterceptors(new OldOptionNames())
                .withSources(new PropertiesConfigSource(commandLine, "SysPropConfigSource", 400))
                .withSources(new EnvConfigSource(environment, 300))
                .withSources(new StartupOptionSources())
                .build();
    }

    private Path yaml(String text) throws IOException {
        return Files.writeString(dir.resolve("chat-ui.yaml"), text);
    }

    /** @return the YAML of one option, one nested key for each part of its name */
    private static String nested(String name, String value) {
        StringBuilder text = new StringBuilder();
        String indent = "";
        for (String part : name.split("\\.")) {
            text.append(indent.isEmpty() ? "" : "\n").append(indent).append(part).append(":");
            indent += "  ";
        }
        return text.append(" ").append(value).append("\n").toString();
    }

    private static String read(SmallRyeConfig config, String name) {
        return config.getOptionalValue(name, String.class).orElse(null);
    }

    private static String variable(String name) {
        return name.replaceAll("[^A-Za-z0-9]", "_").toUpperCase();
    }

    @Test
    void everyOptionTakesEffectFromTheCommandLineTheEnvironmentAndTheYamlFile() throws IOException {
        for (StartupOptions.Option option : StartupOptions.all()) {
            String name = option.name();
            assertEquals("a", read(config(Map.of(name, "a"), Map.of()), name), name + " on the command line");
            assertEquals("b", read(config(Map.of(), Map.of(variable(name), "b")), name), name + " in the environment");
            Path file = yaml(nested(name, "c"));
            assertEquals("c", read(config(Map.of("chat-ui.config", file.toString()), Map.of()), name), name + " in YAML");
            assertEquals("c", read(config(Map.of(), Map.of("CHAT_UI_CONFIG", file.toString())), name),
                    name + " in the YAML file the environment names");
        }
    }

    @Test
    void anOptionWrittenNowhereHasTheDefaultOfTheList() {
        SmallRyeConfig config = config(Map.of("user.home", System.getProperty("user.home")), Map.of());
        for (StartupOptions.Option option : StartupOptions.all()) {
            String expected = option.defaultValue() == null ? null
                    : option.defaultValue().replace("${user.home}", System.getProperty("user.home"));
            assertEquals(expected, read(config, option.name()), option.name());
        }
    }

    @Test
    void theCommandLineIsAboveTheEnvironmentWhichIsAboveTheYamlFile() throws IOException {
        String file = yaml("chat-ui:\n  keybind: from-yaml\n  servers:\n    - http://y1\n    - http://y2\n").toString();
        Map<String, String> environment = Map.of("CHAT_UI_KEYBIND", "from-env", "CHAT_UI_SERVERS", "http://e1,http://e2");
        SmallRyeConfig yamlOnly = config(Map.of("chat-ui.config", file), Map.of());
        SmallRyeConfig withEnvironment = config(Map.of("chat-ui.config", file), environment);
        SmallRyeConfig all = config(Map.of("chat-ui.config", file, "chat-ui.keybind", "from-command",
                "chat-ui.servers", "http://c1"), environment);
        assertEquals("from-yaml", read(yamlOnly, "chat-ui.keybind"));
        assertEquals("from-env", read(withEnvironment, "chat-ui.keybind"));
        assertEquals("from-command", read(all, "chat-ui.keybind"));
        // Several values are replaced as a whole, never added together.
        assertEquals(List.of("http://y1", "http://y2"), yamlOnly.getValues("chat-ui.servers", String.class));
        assertEquals(List.of("http://e1", "http://e2"), withEnvironment.getValues("chat-ui.servers", String.class));
        assertEquals(List.of("http://c1"), all.getValues("chat-ui.servers", String.class));
        assertEquals("http://y1,http://y2", read(yamlOnly, "chat-ui.servers"));
    }

    @Test
    void theFormerNamesOfTheDocsUrlStillCount() {
        String name = "chat-ui.docsearch.url";
        assertEquals("http://old", read(config(Map.of("chatui.docsearch.url", "http://old"), Map.of()), name));
        assertEquals("http://env", read(config(Map.of(), Map.of("DOCSEARCH_URL", "http://env")), name));
        assertEquals("http://new", read(config(Map.of(name, "http://new", "chatui.docsearch.url", "http://old"),
                Map.of("DOCSEARCH_URL", "http://env")), name));
    }

    @Test
    void aNameThatIsNotInTheListStopsTheStart() throws IOException {
        assertEquals(Optional.empty(), ChatUiMain.problem(
                List.of("chat-ui.config", "chat-ui.servers", "chat-ui.servers[0]", "java.home"), null));
        String onTheCommandLine = ChatUiMain.problem(List.of("chat-ui.server", "java.home"), null).orElseThrow();
        assertTrue(onTheCommandLine.contains("on the command line: chat-ui.server "), onTheCommandLine);
        String file = yaml("chat-ui:\n  servers:\n    - http://a\n  harness:\n    model: x\n").toString();
        String inTheFile = ChatUiMain.problem(List.of(), file).orElseThrow();
        assertTrue(inTheFile.contains(file + ": chat-ui.harness.model "), inTheFile);
        assertEquals(Optional.empty(), ChatUiMain.problem(List.of(),
                yaml("quarkus:\n  http:\n    port: 1\nchat-ui:\n  servers:\n    - http://a\n    - http://b\n").toString()));
    }

    @Test
    void aYamlFileThatIsMissingOrBrokenStopsTheStart() throws IOException {
        String missing = dir.resolve("no.yaml").toString();
        assertTrue(ChatUiMain.problem(List.of(), missing).orElseThrow().endsWith(missing));
        for (String broken : List.of("chat-ui: [unclosed", "just a sentence", "- a\n- b\n")) {
            String said = ChatUiMain.problem(List.of(), yaml(broken).toString()).orElseThrow(() -> new AssertionError(broken));
            assertTrue(said.contains("chat-ui.yaml cannot be read as YAML"), said);
        }
    }

    /** YAML takes a name with dots as one key; it would reach no option and nobody would notice. */
    @Test
    void aFlatKeyInTheYamlFileStopsTheStart() throws IOException {
        for (String name : List.of("chat-ui.servers", "quarkus.http.port")) {
            String said = ChatUiMain.problem(List.of(), yaml(name + ": x\n").toString()).orElseThrow();
            assertTrue(said.endsWith("instead of: " + name), said);
        }
    }

    @Test
    void theLogNamesWhatDiffersFromTheDefaultAndHidesTheSecret() throws IOException {
        String file = yaml("chat-ui:\n  keybind: default\n  iolog:\n    compress: true\n").toString();
        List<String> lines = StartupOptionsLog.lines(config(Map.of("chat-ui.config", file,
                "chat-ui.servers", "http://a,http://b", "chat-ui.mcp.key-secret", "do-not-show"),
                Map.of("CHAT_UI_PEERS", "http://p")));
        System.out.println(String.join("\n", lines));
        assertEquals(4, lines.size(), lines.toString());
        assertEquals("chat-ui.servers = http://a,http://b (command line)", lines.get(0));
        assertTrue(lines.get(1).startsWith("chat-ui.keybind = default (") && lines.get(1).contains("chat-ui.yaml"), lines.get(1));
        assertEquals("chat-ui.peers = http://p (environment variable)", lines.get(2));
        assertEquals("chat-ui.mcp.key-secret = (hidden) (command line)", lines.get(3));
        // The defaults under the home directory are resolved from user.home, and are defaults all the same.
        assertEquals(List.of(), StartupOptionsLog.lines(config(Map.of("user.home", "/home/someone"), Map.of())));
    }

    /** An option read from the system properties alone would not count in the environment or the YAML file. */
    @Test
    void noOptionIsReadFromTheSystemPropertiesAlone() throws IOException {
        Pattern direct = Pattern.compile("System\\.getProperty\\(\\s*\"chat-?ui\\.");
        try (Stream<Path> files = Files.walk(Path.of("..").toAbsolutePath().normalize())) {
            List<Path> found = files.filter(f -> f.toString().endsWith(".java") && f.toString().contains("/src/main/"))
                    .filter(f -> direct.matcher(text(f)).find()).toList();
            assertEquals(List.of(), found);
        }
    }

    /** README.md explains every option of the list, with its default, and no other. */
    @Test
    void theReadmeExplainsEveryOption() {
        Map<String, String> explained = new HashMap<>();
        Matcher row = Pattern.compile("(?m)^\\| `((?:chat-ui|quarkus)\\.[^`]+)` \\| [^|]+ \\| ([^|]+) \\|$")
                .matcher(text(Path.of("../README.md")));
        while (row.find()) explained.put(row.group(1), row.group(2));
        assertEquals(StartupOptions.all().stream().map(StartupOptions.Option::name).sorted().toList(),
                explained.keySet().stream().sorted().toList());
        for (StartupOptions.Option option : StartupOptions.all()) {
            String value = option.defaultValue();
            if (value == null || value.equals("default")) continue;
            assertTrue(explained.get(option.name()).contains("`" + value.replace("${user.home}", "~") + "`"),
                    option.name() + ": " + explained.get(option.name()));
        }
        assertFalse(explained.isEmpty());
    }

    private static String text(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
