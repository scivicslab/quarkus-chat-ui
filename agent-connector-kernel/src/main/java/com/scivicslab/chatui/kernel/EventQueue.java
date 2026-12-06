package com.scivicslab.chatui.kernel;

import com.scivicslab.pojoactor.core.ActorRef;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * A queue of events with readers that wait for the next one, as a plain object for one owner (an actor) to run: it has no lock
 * and no thread of its own. A reader is an {@link ActorRef} and a continuation: {@link #take} stores them, and the
 * {@link #offer} that brings the next event sends the continuation to that actor with {@code tell}. No future is made or
 * kept here; the reader that stops waiting {@link #abandon}s its ticket, so an event never goes to a reader that has left.
 *
 * <p>{@link StateOwner#poll} is the waiting side for a synchronous caller.</p>
 *
 * @param <E> the event
 */
public final class EventQueue<E> {

    /** A reader that waits: the continuations that tell its actor what happened. */
    private record Reader<E>(long ticket, Consumer<E> arrived, Runnable cancelled) { }

    private final ArrayDeque<E> events = new ArrayDeque<>();
    private final ArrayDeque<Reader<E>> waiting = new ArrayDeque<>();
    private boolean interrupted;
    private long tickets;

    /** Queues an event, or tells it to the reader that has waited longest. */
    public void offer(E event) {
        Reader<E> reader = waiting.pollFirst();
        if (reader != null) reader.arrived().accept(event);
        else events.addLast(event);
    }

    /**
     * Has the oldest event told to {@code who}: at once when one is queued, with the next {@link #offer} when none is. When the
     * queue is interrupted, {@code who} is told {@code cancelled} instead, at once or when the interrupt comes.
     *
     * @param who       the actor to tell
     * @param arrived   what {@code who} does with the event
     * @param cancelled what {@code who} does when the wait ends without an event
     * @return the ticket to {@link #abandon} when the reader will not wait for any more
     */
    public <W> long take(ActorRef<W> who, BiConsumer<W, E> arrived, Consumer<W> cancelled) {
        long ticket = ++tickets;
        if (interrupted) {
            tellQuietly(who, cancelled);
        } else if (!events.isEmpty()) {
            E event = events.pollFirst();
            tellQuietly(who, w -> arrived.accept(w, event));
        } else {
            waiting.addLast(new Reader<>(ticket, event -> tellQuietly(who, w -> arrived.accept(w, event)),
                    () -> tellQuietly(who, cancelled)));
        }
        return ticket;
    }

    private static <W> void tellQuietly(ActorRef<W> who, Consumer<W> action) {
        who.tell(action).exceptionally(e -> null);   // the reader's actor is closed: nobody waits any more
    }

    /**
     * Takes back a reader that will not wait for any more.
     *
     * @return whether the reader was still waiting; when {@code false}, its event (or its cancel) was already told to it
     */
    public boolean abandon(long ticket) {
        for (Iterator<Reader<E>> it = waiting.iterator(); it.hasNext(); ) {
            if (it.next().ticket() == ticket) {
                it.remove();
                return true;
            }
        }
        return false;
    }

    /** @return the oldest queued event, or {@code null} when none is queued; never waits */
    public E pollNow() {
        return events.pollFirst();
    }

    /** @return whether no event is queued */
    public boolean isEmpty() {
        return events.isEmpty();
    }

    /** Drops every queued event; the readers that wait keep waiting. */
    public void clear() {
        events.clear();
    }

    /**
     * Interrupts the readers for good, until {@link #resume()}: every waiting reader is told it was cancelled, and so is every
     * reader that {@link #take}s from now on. An interrupt that comes before the reader has begun to wait is not lost,
     * as an interrupt of a thread is not.
     */
    public void interrupt() {
        interrupted = true;
        cancelWaiting();
    }

    /** Lets readers wait again after {@link #interrupt()}. */
    public void resume() {
        interrupted = false;
    }

    /** Ends the waits there are now: each waiting reader is told it was cancelled. */
    public void cancelWaiting() {
        ArrayDeque<Reader<E>> readers = new ArrayDeque<>(waiting);
        waiting.clear();
        for (Reader<E> reader : readers) reader.cancelled().run();
    }
}
