package com.scivicslab.chatui.plugin;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * The entry point of one plugin jar ({@code ProviderAndToolPlugins_260912_oo01}).
 *
 * <p>The body finds implementations with {@link java.util.ServiceLoader} on the class loader it
 * loaded the jars named in {@code chat-ui.plugins} into, so a plugin jar lists its implementation
 * in {@code META-INF/services/com.scivicslab.chatui.plugin.ChatUiPlugin}. What a plugin provides
 * is read once at start-up: provider factories, keyed by kind, and conversation tools, keyed by
 * name.</p>
 */
public interface ChatUiPlugin {

    /** @return a short identifier shown in the start-up log and {@code GET /api/plugins} */
    String id();

    /**
     * Hands the plugin the options the instance was started with, once, before any other method but {@link #id()}. A
     * plugin reads its own options here and not from the system properties, so that an option counts wherever it was
     * written: the command line, the environment or the YAML file.
     *
     * @param config reads an option by its name; empty when the option is unset
     */
    default void configure(Function<String, Optional<String>> config) {
    }

    /** @return the provider kinds this plugin adds; empty if none */
    default List<LlmProviderFactory> providerFactories() {
        return List.of();
    }

    /** @return the conversation tools this plugin adds; empty if none */
    default List<ConversationTool> tools() {
        return List.of();
    }

    /**
     * @return the image backends this plugin adds; empty if none, or when it is not configured
     *         ({@code ImageBackendComfyUi_261223_oo01})
     */
    default List<ImageBackend> imageBackends() {
        return List.of();
    }
}
