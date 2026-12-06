package com.scivicslab.chatui.harness;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Records what a turn or a drain told: its events and its ends. A test reads it after the owners have handled what was
 * sent ({@code sync()}), so nothing waits on it.
 */
final class TurnRecorder implements CliProcess.TurnListener, CliProcess.AutonomousListener {

    /** How a turn ended: its status and its failure. */
    record End(int status, IOException failure) { }

    final List<StreamEvent> events = new CopyOnWriteArrayList<>();
    final List<End> ends = new CopyOnWriteArrayList<>();
    final List<Boolean> drained = new CopyOnWriteArrayList<>();

    @Override
    public void onEvent(StreamEvent event) {
        events.add(event);
    }

    @Override
    public void onEnd(int status, IOException failure) {
        ends.add(new End(status, failure));
    }

    @Override
    public void onEnd(boolean surfaced) {
        drained.add(surfaced);
    }

    /** @return the types of the events, in order */
    List<String> types() {
        return events.stream().map(StreamEvent::type).toList();
    }

    /** @return the contents of the events other than the result, in order */
    List<String> contents() {
        return events.stream().filter(e -> !"result".equals(e.type())).map(StreamEvent::content).toList();
    }

    /** @return the statuses the turn ended with, in order */
    List<Integer> statuses() {
        return ends.stream().map(End::status).toList();
    }
}
