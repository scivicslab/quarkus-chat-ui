package com.scivicslab.chatui.comfyui;

import com.scivicslab.chatui.plugin.ImageBackend;
import com.scivicslab.chatui.plugin.ImageProgress;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/** Stub (red run of ImageBackendComfyUi_261223_oo01). */
public final class ComfyUiBackend implements ImageBackend {
    public record Output(String filename, String subfolder, String type) { }
    public record Preview(String extension, byte[] bytes) { }
    public ComfyUiBackend(URI base) { }
    @Override public String id() { return "comfyui"; }
    @Override public List<Path> generate(String g, Map<String, String> v, Path o, Consumer<ImageProgress> p) {
        throw new UnsupportedOperationException("not yet");
    }
    static String promptBody(String graph, String clientId) { throw new UnsupportedOperationException(); }
    static Optional<ImageProgress> progressOf(String msg, String promptId, String preview) { throw new UnsupportedOperationException(); }
    static boolean isEnd(String msg, String promptId) { throw new UnsupportedOperationException(); }
    static Optional<Preview> previewOf(ByteBuffer frame) { throw new UnsupportedOperationException(); }
    static List<Output> outputsOf(String history, String promptId) { throw new UnsupportedOperationException(); }
}
