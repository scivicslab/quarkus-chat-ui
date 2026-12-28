package com.scivicslab.chatui.core.options;

import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.ConfigValue;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.source.yaml.YamlConfigSource;

import org.eclipse.microprofile.config.spi.ConfigSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Adds two places options are read from to those Quarkus has: the YAML file named by {@code chat-ui.config}, and the
 * defaults of {@link StartupOptions}. The command line (400) and the environment (300) are above the YAML file, so a file
 * shared by several instances can be overridden for one of them.
 */
public class StartupOptionSources implements ConfigSourceFactory {

    /** Below the environment (300) and above {@code config/application.properties} of the working directory (260). */
    static final int YAML_ORDINAL = 270;

    /** Below the {@code application.properties} in the jar (250). */
    static final int DEFAULTS_ORDINAL = 100;

    static final String DEFAULTS_NAME = "defaults of quarkus-chat-ui";

    @Override
    public Iterable<ConfigSource> getConfigSources(ConfigSourceContext context) {
        List<ConfigSource> sources = new ArrayList<>();
        sources.add(defaults());
        ConfigValue file = context.getValue(StartupOptions.CONFIG_FILE);
        if (file != null && file.getValue() != null && !file.getValue().isBlank()) {
            try {
                sources.add(yaml(Path.of(file.getValue().strip())));
            } catch (IOException e) {
                throw new IllegalStateException("cannot read " + file.getValue(), e);
            }
        }
        return sources;
    }

    /** @return the default values, as the place of the lowest priority */
    static ConfigSource defaults() {
        Map<String, String> values = new HashMap<>();
        for (StartupOptions.Option option : StartupOptions.all()) {
            if (option.defaultValue() != null) values.put(option.name(), option.defaultValue());
        }
        return new PropertiesConfigSource(values, DEFAULTS_NAME, DEFAULTS_ORDINAL);
    }

    /**
     * @param file the YAML file; a relative path is taken from the working directory
     * @return its values
     * @throws IOException      when it cannot be read
     * @throws RuntimeException when it is not a YAML mapping
     */
    static ConfigSource yaml(Path file) throws IOException {
        Object content = new Yaml(new SafeConstructor(new LoaderOptions())).load(Files.readString(file));
        if (content != null && !(content instanceof Map)) {
            throw new IllegalArgumentException("it holds no \"key: value\" lines");
        }
        return new YamlConfigSource(file.toUri().toURL(), YAML_ORDINAL);
    }
}
