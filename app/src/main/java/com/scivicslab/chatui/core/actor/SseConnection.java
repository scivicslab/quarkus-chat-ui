package com.scivicslab.chatui.core.actor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.pojoactor.core.ActorRef;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.subscription.MultiEmitter;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Owns one ConversationSquad's SSE connections to the browser. {@link #emit} pushes a
 * {@link ChatEvent} to every browser stream that is open; a {@link ConversationSquad} sibling of
 * {@link ChatSession}.
 *
 * <p>This is a plain POJO actor: every field is touched only inside its own messages. The one thing
 * outside it is the {@link Multi} a streamed REST response must be, and that is only a mouth: it holds
 * no queue, lock or thread of its own. Subscribing to it sends {@link #attach} to this actor, ending
 * it (the browser left) sends {@link #detach}, and the events are written to it by this actor alone.</p>
 *
 * <p>Several browser streams can be open at once (one conversation in several tabs); none replaces
 * another. Every event carries a {@code seq} that rises by one, so a browser that lost its stream
 * can say how far it had read ({@code ?after=<seq>}) and be sent the events it missed that matter
 * (the answer, the result, an error, the prompts), not the thinking text, which is replayed as one
 * snapshot instead.</p>
 */
public class SseConnection {

    private static final Logger logger = Logger.getLogger(SseConnection.class.getName());

    /** How much of the turn's activity text is kept for a browser that opens the stream mid-turn. */
    static final int ACTIVITY_TAIL_CHARS = 8000;

    /** How many of the latest replayable events are kept for a browser that missed some. */
    static final int REPLAY_EVENTS = 500;

    /** Events that are never replayed one by one: their text is kept as a snapshot, or means nothing late. */
    private static final Set<String> NOT_REPLAYED = Set.of(
            "thinking", "answer_delta", "answer_retract", "thinking_snapshot", "answer_snapshot", "heartbeat");

    private final ObjectMapper mapper;
    private ActorRef<SseConnection> self;

    private long seq;
    private long nextStreamId;

    /** The browser streams that are open. */
    private final Map<Long, MultiEmitter<? super String>> streams = new LinkedHashMap<>();

    private record Sent(long seq, String json) { }

    /** The latest replayable events, oldest first. */
    private final ArrayDeque<Sent> replay = new ArrayDeque<>();

    /**
     * The "thinking" text emitted since the current turn began, whether or not a browser was
     * connected. It is what the pane was showing, and what a browser that left the conversation and
     * came back needs in order to show it again. Cleared when the turn's answer, result or error is
     * emitted, since the pane drops its activity text at those events too.
     */
    private final StringBuilder activity = new StringBuilder();

    /**
     * The provisional answer the pane is showing for the current step: the {@code answer_delta}
     * text since the step began, until it is taken back, or the turn's answer, result or error is
     * emitted. A browser that opens the stream mid-step is sent it as an {@code answer_snapshot}.
     */
    private final StringBuilder answer = new StringBuilder();

    public SseConnection(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** Gives the actor its own reference, which the streams it makes use to reach it. */
    public void setSelf(ActorRef<SseConnection> self) {
        this.self = self;
    }

    /**
     * Makes one browser stream. Called by {@code ChatResource} when the browser opens the SSE
     * endpoint (including on reconnect). Nothing is sent until the browser subscribes; then
     * {@link #attach} runs in this actor.
     *
     * @param after the {@code seq} of the last event the browser read, or {@code null} for a page
     *              that has just loaded and drew the history from {@code GET /conversation}
     */
    public Multi<String> openStream(Long after) {
        long id = ++nextStreamId;
        ActorRef<SseConnection> me = self;
        return Multi.createFrom().<String>emitter(emitter -> {
            emitter.onTermination(() -> me.tell(a -> a.detach(id)));
            me.tell(a -> a.attach(id, emitter, after));
        });
    }

    /** Registers a stream and gives it what it missed: replayable events after {@code after}, then the snapshots. */
    public void attach(long id, MultiEmitter<? super String> emitter, Long after) {
        streams.put(id, emitter);
        if (after != null) {
            for (Sent sent : replay) {
                if (sent.seq() > after) write(emitter, sent.json());
            }
        }
        if (!activity.isEmpty()) write(emitter, toJson(ChatEvent.thinkingSnapshot(activity.toString()), null));
        if (!answer.isEmpty()) write(emitter, toJson(ChatEvent.answerSnapshot(answer.toString()), null));
    }

    /** Forgets a stream the browser closed. */
    public void detach(long id) {
        streams.remove(id);
    }

    /** Sends the event to every open stream, and keeps what a browser that was away will need. */
    public void emit(ChatEvent event) {
        remember(event);
        String json = toJson(event, ++seq);
        if (!NOT_REPLAYED.contains(event.type())) {
            replay.addLast(new Sent(seq, json));
            while (replay.size() > REPLAY_EVENTS) replay.removeFirst();
        }
        for (Map.Entry<Long, MultiEmitter<? super String>> stream : streams.entrySet()) {
            write(stream.getValue(), json);
        }
    }

    private void remember(ChatEvent event) {
        switch (event.type()) {
            case "thinking" -> {
                if (event.content() == null) return;
                activity.append(event.content());
                trimActivity();
            }
            case "answer_delta" -> {
                if (event.content() != null) answer.append(event.content());
            }
            case "answer_snapshot" -> {
                answer.setLength(0);
                if (event.content() != null) answer.append(event.content());
            }
            case "answer_retract" -> {
                // The pane moves the provisional text to its thinking trace; keep the same.
                activity.append(answer);
                trimActivity();
                answer.setLength(0);
            }
            case "delta", "result", "error" -> {
                activity.setLength(0);
                answer.setLength(0);
            }
            default -> { }
        }
    }

    private void trimActivity() {
        if (activity.length() > ACTIVITY_TAIL_CHARS) {
            activity.delete(0, activity.length() - ACTIVITY_TAIL_CHARS);
        }
    }

    private String toJson(ChatEvent event, Long sequence) {
        try {
            ObjectNode node = mapper.valueToTree(event);
            if (sequence != null) node.put("seq", sequence);
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to serialize ChatEvent", e);
            return "{\"type\":\"error\",\"content\":\"event could not be serialized\"}";
        }
    }

    private void write(MultiEmitter<? super String> emitter, String json) {
        try {
            emitter.emit(json);
        } catch (Exception e) {
            // The stream may have been cancelled by the client (browser navigated away); its detach is on the way.
            logger.log(Level.FINE, "SSE emit skipped (stream closed): " + e.getMessage());
        }
    }

    /** Ends every stream, for a conversation that is going away. */
    public void complete() {
        for (MultiEmitter<? super String> emitter : streams.values()) {
            try { emitter.complete(); } catch (Exception e) { logger.log(Level.FINE, "SSE complete skipped", e); }
        }
        streams.clear();
    }
}
