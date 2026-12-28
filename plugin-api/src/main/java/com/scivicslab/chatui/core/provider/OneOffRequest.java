package com.scivicslab.chatui.core.provider;

import java.util.function.Consumer;

/**
 * One question to a model outside any conversation ({@code ProjectDefaultAndHelperModel_261228_oo01}): the helpers'
 * work, such as a translation or the check of an answer for a promise.
 *
 * @param prompt              the whole instruction, standing on its own
 * @param model               the model to ask, or {@code null} for the one the provider picks itself
 * @param backgroundSubmitter for a question nobody waits for, the name a job queue counts it under; {@code null} when
 *                            somebody waits. A provider with no queue answers both alike
 * @param onDelta             receives the reply piece by piece as it is written, or {@code null}
 */
public record OneOffRequest(String prompt, String model, String backgroundSubmitter, Consumer<String> onDelta) {

    /** @return a question somebody waits for, answered in one piece */
    public static OneOffRequest waitedFor(String prompt) {
        return new OneOffRequest(prompt, null, null, null);
    }

    /** @return a question somebody watches the answer of */
    public static OneOffRequest streaming(String prompt, Consumer<String> onDelta) {
        return new OneOffRequest(prompt, null, null, onDelta);
    }

    /** @return a question nobody waits for, which gives way to the others where the server can order them */
    public static OneOffRequest inBackground(String prompt, String submitter) {
        return new OneOffRequest(prompt, null, submitter, null);
    }

    /** @return the same question for {@code model} */
    public OneOffRequest to(String model) {
        return new OneOffRequest(prompt, model, backgroundSubmitter, onDelta);
    }
}
