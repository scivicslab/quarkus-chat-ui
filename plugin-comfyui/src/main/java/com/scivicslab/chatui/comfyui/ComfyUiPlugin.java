package com.scivicslab.chatui.comfyui;

import com.scivicslab.chatui.plugin.ChatUiPlugin;
import com.scivicslab.chatui.plugin.ImageBackend;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Adds ComfyUI as an image backend ({@code ImageBackendComfyUi_261223_oo01}) when {@code chat-ui.comfyui.url} names
 * the server. Without it the plugin adds nothing, and a Workflow's image row fails with a message saying so.
 */
public final class ComfyUiPlugin implements ChatUiPlugin {

    /** The start-up option naming the server, such as {@code http://192.168.5.19:8188}. */
    public static final String URL_PROPERTY = "chat-ui.comfyui.url";

    private Function<String, Optional<String>> config = name -> Optional.empty();

    @Override
    public void configure(Function<String, Optional<String>> config) {
        this.config = config;
    }

    @Override
    public String id() {
        return "comfyui";
    }

    @Override
    public List<ImageBackend> imageBackends() {
        return backendsFor(config.apply(URL_PROPERTY).orElse(null));
    }

    /** @return the backend for the server at {@code url}, or none when it is blank */
    static List<ImageBackend> backendsFor(String url) {
        if (url == null || url.isBlank()) return List.of();
        return List.of(new ComfyUiBackend(URI.create(url.strip())));
    }
}
