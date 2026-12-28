package com.scivicslab.chatui.core.options;

import io.smallrye.config.ConfigSourceInterceptor;
import io.smallrye.config.ConfigSourceInterceptorContext;
import io.smallrye.config.ConfigValue;

import java.util.List;
import java.util.Map;

/**
 * Lets a start-up option that was renamed still be set under its former names. The value that counts is the one written
 * in the place of the highest priority, whichever name it has there; in the same place the present name comes first.
 */
public class OldOptionNames implements ConfigSourceInterceptor {

    /** The former names of an option, by its present name. {@code DOCSEARCH_URL} is an environment variable. */
    static final Map<String, List<String>> FORMER_NAMES =
            Map.of("chat-ui.docsearch.url", List.of("chatui.docsearch.url", "DOCSEARCH_URL"));

    @Override
    public ConfigValue getValue(ConfigSourceInterceptorContext context, String name) {
        ConfigValue best = context.proceed(name);
        for (String former : FORMER_NAMES.getOrDefault(name, List.of())) {
            ConfigValue value = context.proceed(former);
            if (value == null || value.getValue() == null || value.getValue().isBlank()) continue;
            if (best == null || value.getConfigSourceOrdinal() > best.getConfigSourceOrdinal()) {
                best = value.withName(name);
            }
        }
        return best;
    }
}
