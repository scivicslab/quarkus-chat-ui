package com.scivicslab.chatui.narration;

import java.util.ArrayList;
import java.util.List;

import com.scivicslab.chatui.core.iolog.IoLogView;

/**
 * What a Local LLM reads to say what a conversation's turn is doing, and the instruction it reads it under
 * ({@code TurnNarration_261221_oo01}).
 *
 * <p>A model that keeps calling tools sends the person nothing but a stream of calls until the turn ends. The steps
 * it has taken so far are already in the I/O log as {@code turnN/stepM/llm} and {@code turnN/stepM/tool} rows, an
 * llm row being written before the calls it decided are run. This class turns one turn's steps into a short text a
 * model can read: what the person asked, how long the turn has run, and the last {@link #STEPS_READ} steps with the
 * tools they called, why, and what came back. Calls of the last model step that have no result yet are named as
 * still running.</p>
 *
 * <p>Pure: it touches neither the log nor a model.</p>
 */
public final class TurnNarrationPrompt {

    /** How many of the turn's most recent steps are read. What the turn is doing now is in its last steps. */
    static final int STEPS_READ = 12;

    /** How much of the person's prompt is passed on; the purpose is in its first lines. */
    static final int PROMPT_CHARS = 800;

    /** How much of a model step's text is passed on. */
    static final int THOUGHT_CHARS = 400;

    /** How much of a call's arguments is passed on. */
    static final int ARGUMENT_CHARS = 300;

    /** How much of a tool's result is passed on. */
    static final int RESULT_CHARS = 300;

    /**
     * The text to hand the model, and the figures shown with its answer.
     *
     * @param text       the material
     * @param turn       the turn it was read from
     * @param modelSteps how many model steps the turn has recorded
     * @param toolCalls  how many tool results the turn has recorded
     */
    public record Material(String text, int turn, int modelSteps, int toolCalls) {}

    private TurnNarrationPrompt() {}

    /**
     * Builds the material from one turn's steps.
     *
     * @param turn               the turn, as {@link IoLogView#traceTurn} reads it; may be {@code null}
     * @param runningSinceMillis when the turn started if it is still running, {@code null} if it has ended
     * @param nowMillis          the moment to measure the running time against
     * @return the material, or {@code null} when the turn has no step recorded
     */
    public static Material material(IoLogView.TraceTurn turn, Long runningSinceMillis, long nowMillis) {
        if (turn == null || turn.steps() == null || turn.steps().isEmpty()) return null;
        List<IoLogView.TraceStep> steps = turn.steps();
        int modelSteps = 0;
        int toolCalls = 0;
        for (IoLogView.TraceStep s : steps) {
            if ("tool".equals(s.kind())) toolCalls++;
            else modelSteps++;
        }

        StringBuilder out = new StringBuilder();
        out.append("The person asked (turn ").append(turn.turn()).append("):\n")
                .append(clip(turn.userPrompt(), PROMPT_CHARS)).append("\n\n");
        if (runningSinceMillis != null) {
            long minutes = Math.max(0, (nowMillis - runningSinceMillis) / 60_000L);
            out.append("The turn has been running for ").append(minutes).append(" minutes and has not ended.");
        } else {
            out.append("The turn has ended.");
        }
        out.append(" So far it has made ").append(modelSteps).append(" model steps and ")
                .append(toolCalls).append(" tool calls.");
        int from = Math.max(0, steps.size() - STEPS_READ);
        out.append(from > 0 ? " The last " + (steps.size() - from) + " steps follow, oldest first.\n\n"
                            : " Its steps follow, oldest first.\n\n");

        for (IoLogView.TraceStep s : steps.subList(from, steps.size())) {
            String step = stepName(s.label());
            if ("tool".equals(s.kind())) {
                out.append(step).append(", tool ").append(s.toolName().strip()).append(":\n")
                        .append("  input: ").append(clip(s.toolInput(), ARGUMENT_CHARS)).append("\n")
                        .append("  result: ").append(clip(s.observation(), RESULT_CHARS)).append("\n");
            } else {
                out.append(step).append(", model:\n");
                if (!s.thought().isBlank()) out.append("  said: ").append(clip(s.thought(), THOUGHT_CHARS)).append("\n");
                for (String call : calls(s.toolCalls())) out.append("  called: ").append(clip(call, ARGUMENT_CHARS)).append("\n");
            }
        }

        if (runningSinceMillis != null) {
            for (String call : runningCalls(steps)) {
                out.append("\nStill running: ").append(clip(call, ARGUMENT_CHARS));
            }
        }
        return new Material(out.toString().strip(), turn.turn(), modelSteps, toolCalls);
    }

    /**
     * The instruction the material is sent under.
     *
     * @param material     what {@link #material} built
     * @param languageName the language the person reads, as {@code TranslationLanguages} names it
     * @return the whole prompt, ending with the material unchanged
     */
    public static String of(String material, String languageName) {
        return """
                Below is the record of an AI agent's current turn: what the person asked, and the steps the agent \
                has taken, each a model step (what it said and the tools it decided to call, with the reason it gave) \
                or a tool call (its input and the start of its result).

                The record says whether the turn has ended or is still running. Answer the person in %s.

                If the turn has ended, your first sentence says that the turn has ended. Then explain what the agent \
                did in the turn: the files, programs or documents it read or changed, and which part of the \
                person's request it answered. Do not write that it is still working.

                If the turn is still running, explain what the agent is doing right now:
                - what it is working on, naming the files, programs or documents it is reading or changing;
                - which part of the person's request that work serves;
                - how far it has got;
                - if the record shows it stuck, for example calling the same tool with the same input again and \
                again, or the same error coming back, say so.

                Write three to five sentences of plain prose. Use only what the record shows; do not guess at \
                anything it does not contain. No preamble, no headings.

                Record:""".formatted(languageName) + "\n\n" + material;
    }

    /** @return the calls of a model step, one per line of its recorded {@code TOOL_CALLS} */
    private static List<String> calls(String toolCalls) {
        List<String> out = new ArrayList<>();
        if (toolCalls == null) return out;
        for (String line : toolCalls.split("\n")) {
            if (!line.isBlank()) out.add(line.strip());
        }
        return out;
    }

    /**
     * The calls of the last model step that have no tool result after them yet. A step's results are recorded in
     * the order its calls were decided, so the first results answer the first calls.
     */
    private static List<String> runningCalls(List<IoLogView.TraceStep> steps) {
        for (int i = steps.size() - 1; i >= 0; i--) {
            IoLogView.TraceStep s = steps.get(i);
            if ("tool".equals(s.kind())) continue;
            List<String> decided = calls(s.toolCalls());
            int answered = steps.size() - 1 - i;
            return answered >= decided.size() ? List.of() : decided.subList(answered, decided.size());
        }
        return List.of();
    }

    /** @return {@code "step3"} from {@code "turn7/step3/tool"}, or the label as it is */
    private static String stepName(String label) {
        String[] parts = label == null ? new String[0] : label.split("/");
        return parts.length >= 2 ? parts[1] : String.valueOf(label);
    }

    private static String clip(String s, int max) {
        String t = s == null ? "" : s.strip();
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }
}
