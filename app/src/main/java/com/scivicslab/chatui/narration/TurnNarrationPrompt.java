package com.scivicslab.chatui.narration;

import com.scivicslab.chatui.core.iolog.IoLogView;

/** Stub: replaced by the implementation once the tests are seen failing. */
public final class TurnNarrationPrompt {

    static final int THOUGHT_CHARS = 400;
    static final int ARGUMENT_CHARS = 300;
    static final int RESULT_CHARS = 300;

    public record Material(String text, int turn, int modelSteps, int toolCalls) {}

    private TurnNarrationPrompt() {}

    public static Material material(IoLogView.TraceTurn turn, Long runningSinceMillis, long nowMillis) {
        return new Material("", 0, 0, 0);
    }

    public static String of(String material) {
        return "";
    }
}
