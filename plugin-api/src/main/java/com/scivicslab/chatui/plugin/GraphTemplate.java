package com.scivicslab.chatui.plugin;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fills the {@code {{name}}} placeholders of a graph template ({@code ImageBackendComfyUi_261223_oo01}).
 *
 * <p>A placeholder that is a whole JSON string ({@code "{{seed}}"}) and whose value is an integer becomes that number,
 * so a numeric input stays a number. Any other placeholder is replaced inside its string with the value escaped for
 * JSON, so a prompt with quotes or new lines cannot break the graph. A placeholder without a value is an error.</p>
 */
public final class GraphTemplate {

    private static final Pattern WHOLE = Pattern.compile("\"\\{\\{([A-Za-z][A-Za-z0-9_]*)\\}\\}\"");
    private static final Pattern INNER = Pattern.compile("\\{\\{([A-Za-z][A-Za-z0-9_]*)\\}\\}");
    private static final Pattern INTEGER = Pattern.compile("-?\\d+");

    private GraphTemplate() { }

    /**
     * @return the graph with every placeholder filled
     * @throws IllegalArgumentException naming the first placeholder that has no value
     */
    public static String fill(String template, Map<String, String> values) {
        Matcher whole = WHOLE.matcher(template);
        StringBuilder out = new StringBuilder();
        while (whole.find()) {
            String value = valueOf(whole.group(1), values);
            String replacement = INTEGER.matcher(value).matches() ? value : "\"" + escape(value) + "\"";
            whole.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        whole.appendTail(out);
        Matcher inner = INNER.matcher(out.toString());
        StringBuilder done = new StringBuilder();
        while (inner.find()) {
            inner.appendReplacement(done, Matcher.quoteReplacement(escape(valueOf(inner.group(1), values))));
        }
        inner.appendTail(done);
        return done.toString();
    }

    private static String valueOf(String name, Map<String, String> values) {
        String v = values.get(name);
        if (v == null) throw new IllegalArgumentException("the graph needs {{" + name + "}}, which has no value");
        return v;
    }

    /** @return {@code s} escaped for the inside of a JSON string */
    static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.toString();
    }
}
