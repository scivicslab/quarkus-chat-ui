package com.scivicslab.chatui.core.actor;

/**
 * The System Log lines a turn writes for each tool call and for the model's text between calls
 * (TurnStepsInSystemLog_261221_oo01), so what the center pane streams can still be read after the
 * person switches to another conversation. Each line is one line: newlines become a space, and the
 * argument, result or text is cut to its first characters.
 */
public final class TurnLogLine {

    /** Characters of a call's arguments and of its result kept in a line; the center pane's Observation shows as many. */
    public static final int ARGUMENT_CHARS = 200;
    /** Characters of the model's text kept in a line. */
    public static final int TEXT_CHARS = 300;

    private TurnLogLine() {
    }

    /**
     * The line written when a tool call starts.
     *
     * @param label         the step label, {@code turnN/stepM}
     * @param name          the tool's name
     * @param argumentsJson the call's arguments
     * @return {@code turnN/stepM/tool start: NAME <arguments>}
     */
    public static String toolStart(String label, String name, String argumentsJson) {
        return label + "/tool start: " + name + " " + clip(argumentsJson, ARGUMENT_CHARS);
    }

    /**
     * The line written when a tool call's result comes back.
     *
     * @param label       the step label, {@code turnN/stepM}
     * @param name        the tool's name
     * @param observation the result, {@code error: ...} when the call failed
     * @return {@code turnN/stepM/tool result: NAME <result>}
     */
    public static String toolResult(String label, String name, String observation) {
        return label + "/tool result: " + name + " " + clip(observation, ARGUMENT_CHARS);
    }

    /**
     * The level of a result line: a failed call is a warning.
     *
     * @param observation the result
     * @return {@code WARNING} when the result starts with {@code error:}, otherwise {@code INFO}
     */
    public static String resultType(String observation) {
        return observation != null && observation.startsWith("error:") ? "WARNING" : "INFO";
    }

    /**
     * The line holding the model's text.
     *
     * @param label the step label, {@code turnN/stepM}
     * @param text  what the model wrote
     * @return {@code turnN/stepM/llm said: <text>}, or {@code null} when the text is blank, so nothing is written
     */
    public static String said(String label, String text) {
        if (text == null || text.isBlank()) return null;
        return label + "/llm said: " + clip(text, TEXT_CHARS);
    }

    /**
     * Makes a value fit on one line.
     *
     * @param value the value, possibly {@code null}
     * @param max   the most characters kept
     * @return the value with each run of whitespace made one space, trimmed, cut to {@code max} characters with {@code …} added when cut
     */
    static String clip(String value, int max) {
        if (value == null) return "";
        String one = value.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }
}
