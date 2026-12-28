package com.scivicslab.chatui.core.options;

import io.quarkus.runtime.StartupEvent;
import io.smallrye.config.ConfigValue;
import io.smallrye.config.SmallRyeConfig;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

import org.eclipse.microprofile.config.ConfigProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/** Writes to the log, at start-up, each option that differs from its default: its name, its value and where it was written. */
@ApplicationScoped
public class StartupOptionsLog {

    private static final Logger LOG = Logger.getLogger(StartupOptionsLog.class.getName());

    void onStart(@Observes StartupEvent event) {
        List<String> lines = lines(ConfigProvider.getConfig().unwrap(SmallRyeConfig.class));
        if (lines.isEmpty()) LOG.info("Start-up options: all at their defaults");
        lines.forEach(line -> LOG.info("Start-up option " + line));
    }

    /** @return {@code name = value (place)} for each option that differs from its default, in the order of the list */
    static List<String> lines(SmallRyeConfig config) {
        List<String> lines = new ArrayList<>();
        for (StartupOptions.Option option : StartupOptions.all()) {
            ConfigValue value = config.getConfigValue(option.name());
            if (value.getValue() == null || value.getValue().isBlank()) continue;
            if (value.getValue().equals(option.defaultValue())) continue;
            // A default that names the home directory reads differently from the text in the list.
            if (place(value).equals(StartupOptionSources.DEFAULTS_NAME)) continue;
            lines.add(option.name() + " = " + (option.secret() ? "(hidden)" : value.getValue())
                    + " (" + place(value) + ")");
        }
        return lines;
    }

    private static String place(ConfigValue value) {
        String source = String.valueOf(value.getSourceName());
        if (source.contains("SysPropConfigSource")) return "command line";
        if (source.contains("EnvConfigSource")) return "environment variable";
        // The configuration library writes the name of a file or map as PropertiesConfigSource[source=name].
        int name = source.indexOf("[source=");
        return name < 0 ? source : source.substring(name + "[source=".length(), source.length() - 1);
    }
}
