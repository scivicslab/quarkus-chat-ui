package com.scivicslab.chatui.core.actor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;
import io.smallrye.mutiny.helpers.test.AssertSubscriber;

import java.util.List;

/**
 * A {@link SseConnection} run as an actor, with subscribers standing in for browser streams. The tests
 * talk to it the way the application does: through its mailbox only.
 */
final class SseRig implements AutoCloseable {

    private final ObjectMapper mapper = new ObjectMapper();
    private final ActorSystem system = new ActorSystem("sse-rig");
    final ActorRef<SseConnection> ref;

    SseRig() {
        ref = system.actorOf("rig.sse", new SseConnection(mapper));
        ref.tell(s -> s.setSelf(ref)).join();
    }

    /** One browser stream, opened as ChatResource opens it: the actor makes the stream, the browser subscribes. */
    final class Browser {
        private final AssertSubscriber<String> subscriber;

        Browser(Long after) {
            subscriber = ref.ask(s -> s.openStream(after)).join().subscribe()
                    .withSubscriber(AssertSubscriber.create(Long.MAX_VALUE));
            settle();
        }

        /** The events received so far, after everything sent to the actor has been handled. */
        List<JsonNode> events() {
            settle();
            return subscriber.getItems().stream().map(s -> {
                try { return mapper.readTree(s); } catch (Exception e) { throw new IllegalStateException(e); }
            }).toList();
        }

        List<String> types() {
            return events().stream().map(e -> e.get("type").asText()).toList();
        }

        long lastSeq() {
            return events().stream().filter(e -> e.has("seq")).mapToLong(e -> e.get("seq").asLong()).max().orElse(-1);
        }

        /** The browser goes away: tab closed, network lost. */
        void leave() {
            subscriber.cancel();
            settle();
        }
    }

    Browser open() { return new Browser(null); }

    Browser reopenAfter(long seq) { return new Browser(seq); }

    void emit(ChatEvent event) {
        ref.tell(s -> s.emit(event));
    }

    /** Returns when every message sent so far has been handled (the mailbox is FIFO). */
    void settle() {
        ref.ask(s -> 0).join();
    }

    @Override
    public void close() {
        system.terminate();
    }
}
