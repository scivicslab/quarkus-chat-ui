package com.scivicslab.chatui.comfyui;

import com.scivicslab.chatui.plugin.ChatUiPlugin;
import com.scivicslab.chatui.plugin.ImageBackend;

import java.util.List;

/** Stub (red run of ImageBackendComfyUi_261223_oo01). */
public final class ComfyUiPlugin implements ChatUiPlugin {
    @Override public String id() { return "comfyui"; }
    static List<ImageBackend> backendsFor(String url) { throw new UnsupportedOperationException(); }
}
