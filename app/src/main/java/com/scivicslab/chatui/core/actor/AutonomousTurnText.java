package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.core.rest.ChatEvent;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Shows the text of a turn the provider's CLI started by itself, and collects it for the record.
 *
 * <p>The provider sends the text in pieces. They are shown as one provisional answer that grows, as a prompted turn's
 * step is ({@link StepAnswerStream}), and the turn's result replaces it with the whole text in one {@code delta}. Text
 * the CLI takes back is removed from both. Every other event goes on to the pane as it is.</p>
 */
final class AutonomousTurnText implements Consumer<ChatEvent> {

    private final Consumer<ChatEvent> pane;
    private final BiConsumer<String, String> record;
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder thinking = new StringBuilder();
    /** Where the response being streamed now begins in {@link #text}: after the last tool result. */
    private int responseStart;
    private StepAnswerStream shown;

    /**
     * @param pane   takes what the browser is sent
     * @param record takes a finished turn's text and thinking; not called for a turn without text
     */
    AutonomousTurnText(Consumer<ChatEvent> pane, BiConsumer<String, String> record) {
        this.pane = pane;
        this.record = record;
        this.shown = new StepAnswerStream(pane);
    }

    @Override
    public void accept(ChatEvent event) {
        switch (event.type()) {
            case "delta" -> {
                if (event.content() == null) return;
                text.append(event.content());
                shown.accept(event.content());
            }
            case "text_withdrawn" -> {
                if (StepAnswerStream.endsWith(text, event.content())) cutTo(text.length() - event.content().length());
            }
            case "retraction" -> cutTo(responseStart);
            case "result" -> {
                if (!text.toString().isBlank()) record.accept(text.toString(), thinking.toString());
                showWhole();
                pane.accept(event);
            }
            default -> {
                if ("thinking".equals(event.type()) && event.content() != null) thinking.append(event.content());
                if ("tool_result".equals(event.type())) responseStart = text.length();
                pane.accept(event);
            }
        }
    }

    /** The provider has no more events for now. Text whose result has not come stays on the screen. */
    void close() { showWhole(); }

    private void cutTo(int length) {
        text.setLength(length);
        shown.discardFrom(length);
    }

    private void showWhole() {
        if (!text.toString().isBlank()) pane.accept(ChatEvent.delta(text.toString()));
        text.setLength(0);
        thinking.setLength(0);
        responseStart = 0;
        shown = new StepAnswerStream(pane);
    }
}
