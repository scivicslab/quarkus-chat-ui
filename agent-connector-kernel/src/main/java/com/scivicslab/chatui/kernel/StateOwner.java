package com.scivicslab.chatui.kernel;

import com.scivicslab.pojoactor.core.ActorClosedException;
import com.scivicslab.pojoactor.core.ActorRef;

import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The handle to state that one actor owns: the state is a plain object, every use of it is a message, and any thread may send one.
 * {@link #run} and {@link #ask} are answered after every message sent before them; {@link #tell} does not wait.
 *
 * @param <S> the plain state
 */
public final class StateOwner<S> implements AutoCloseable {

    private final ActorRef<S> owner;

    /**
     * @param name  the owner's name, for logs
     * @param state the plain state the owner runs
     */
    public StateOwner(String name, S state) {
        this.owner = new ActorRef<>(name, state);
    }

    /** Asks the owner a question about the state, or has it change the state and say what happened; the caller waits for the answer. */
    public <R> R ask(Function<S, R> call) {
        try {
            return owner.ask(call).join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            throw e;
        }
    }

    /** Has the owner change the state; the caller waits until it has. */
    public void run(Consumer<S> change) {
        ask(s -> {
            change.accept(s);
            return null;
        });
    }

    /** Has the owner change the state; the caller does not wait. A change sent after {@link #close()} is dropped. */
    public void tell(Consumer<S> change) {
        owner.tell(change).exceptionally(e -> null);
    }

    /** The reading side of one {@link #poll}: an actor's plain state that the queue's owner tells the outcome of the wait. */
    private static final class Reading<E> {
        E event;
        boolean arrived;
        boolean cancelled;

        void arrive(E e) {
            event = e;
            arrived = true;
        }

        void cancel() {
            cancelled = true;
        }
    }

    /** How long the caller of {@link #poll} sleeps between two looks at its reader. */
    private static final long LOOK_EVERY_MILLIS = 2;

    /**
     * Waits for the next event of a queue the state holds, at most {@code timeoutMillis}. The reader is an actor of its own
     * that the queue tells the event; the owner stays free to take the next message. This is a synchronous boundary: the
     * caller's thread looks at its reader (one {@code ask}) until the reader is told something or the time is out.
     *
     * @return the event, or {@code null} when none arrived in time
     * @throws InterruptedException when the caller is interrupted, or the wait was cancelled with {@link EventQueue#cancelWaiting()}
     */
    public <E> E poll(Function<S, EventQueue<E>> queue, long timeoutMillis) throws InterruptedException {
        ActorRef<Reading<E>> reader = new ActorRef<>("poll-reader", new Reading<>());
        boolean interrupted = false;
        try {
            long ticket = ask(s -> queue.apply(s).take(reader, Reading::arrive, Reading::cancel));
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            try {
                while (true) {
                    Reading<E> seen = reader.ask(r -> r.arrived || r.cancelled ? r : null).join();
                    if (seen != null) return outcome(seen);
                    if (System.nanoTime() - deadline >= 0) break;
                    Thread.sleep(LOOK_EVERY_MILLIS);
                }
            } catch (InterruptedException e) {
                // An event the queue told this reader just before the interrupt is not dropped: it is returned, and the
                // interrupt is kept for the caller's next wait.
                Reading<E> last = settle(queue, ticket, reader);
                if (!last.arrived) throw e;
                interrupted = true;
                return last.event;
            }
            return outcome(settle(queue, ticket, reader));
        } finally {
            reader.close();
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Takes the reader off the queue, then reads what the queue told it before that: its tell was queued ahead of this ask. */
    private <E> Reading<E> settle(Function<S, EventQueue<E>> queue, long ticket, ActorRef<Reading<E>> reader) {
        run(s -> queue.apply(s).abandon(ticket));
        return reader.ask(r -> r).join();
    }

    private static <E> E outcome(Reading<E> reading) throws InterruptedException {
        if (reading.arrived) return reading.event;
        if (reading.cancelled) throw new InterruptedException("the wait was cancelled");
        return null;
    }

    /** @return whether the owner still runs */
    public boolean isAlive() {
        return owner.isAlive();
    }

    /** Stops the owner. */
    @Override
    public void close() {
        try {
            owner.close();
        } catch (ActorClosedException ignored) {
            // already closed
        }
    }
}
