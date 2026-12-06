package com.scivicslab.chatui.audittrail;

import com.scivicslab.pojoactor.core.ActorRef;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.subscription.MultiEmitter;

import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A streamed REST response whose elements are made by blocking work (one model call). The work runs on
 * its own virtual thread ({@code tellNow}) of a feed actor, which may wait for the model; every element is handed to the feed actor by
 * {@code tell}, so the {@link Multi} (the mouth a streamed response must be) is written by that actor
 * alone, in order. The feed ends the stream and closes itself when the work ends, however it ends.
 */
final class PooledStream {

    private static final Logger LOG = Logger.getLogger(PooledStream.class.getName());

    /** The blocking work: calls {@code send} for each element, in order, then returns. */
    @FunctionalInterface
    interface Work {
        void run(Consumer<String> send) throws Exception;
    }

    /** The plain object the feed actor wraps: the only holder of the emitter. */
    private static final class Feed {
        private final MultiEmitter<? super String> emitter;

        Feed(MultiEmitter<? super String> emitter) {
            this.emitter = emitter;
        }

        void send(String element) {
            emitter.emit(element);
        }

        void end() {
            emitter.complete();
        }
    }

    private PooledStream() { }

    /**
     * @param work      the work
     * @param onFailure the element sent when the work throws, built from the failure
     */
    static Multi<String> of(Work work, Function<Throwable, String> onFailure) {
        return Multi.createFrom().<String>emitter(emitter -> {
            ActorRef<Feed> feed = new ActorRef<>("pooled-stream", new Feed(emitter));
            feed.tellNow(f -> {
                try {
                    work.run(element -> feed.tell(x -> x.send(element)));
                } catch (Throwable t) {
                    LOG.log(Level.WARNING, "Streamed work failed: " + t.getMessage());
                    String element = onFailure.apply(t);
                    feed.tell(x -> x.send(element));
                }
                // The end goes through the mailbox like every element, so it comes after them; this virtual thread waits
                // for it, then closes the feed (close() from the feed's own tellNow work does not wait for itself).
                try {
                    feed.tell(Feed::end).join();
                } finally {
                    feed.close();
                }
            });
        });
    }
}
