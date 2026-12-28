package com.scivicslab.chatui.core.actor;

/**
 * A provider and one of its models, as a project's Default model and Helper model name them
 * ({@code ProjectDefaultAndHelperModel_261228_oo01}). Written {@code claude/haiku}: a provider kind holds no slash, a
 * model name may.
 *
 * @param kind  the provider kind
 * @param model the model name
 */
public record ModelChoice(String kind, String model) {

    /**
     * @param text a choice as {@link #toString} writes it
     * @return the choice, or {@code null} for a blank text, which leaves the choice to the program (Auto)
     * @throws IllegalArgumentException when it names no provider or no model
     */
    public static ModelChoice parse(String text) {
        if (text == null || text.isBlank()) return null;
        String t = text.strip();
        int slash = t.indexOf('/');
        if (slash <= 0 || slash == t.length() - 1) {
            throw new IllegalArgumentException("not a provider and a model, written provider/model: " + t);
        }
        return new ModelChoice(t.substring(0, slash), t.substring(slash + 1));
    }

    @Override
    public String toString() {
        return kind + "/" + model;
    }
}
