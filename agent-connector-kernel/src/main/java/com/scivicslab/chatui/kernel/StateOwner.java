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

    /**
     * Waits for the next event of a queue the state holds, at most {@code timeoutMillis}. The reader is a {@link SyncWaiter}: an
     * actor of its own that the queue tells the event, so the owner stays free to take the next message. This is a synchronous
     * boundary: the caller's thread looks at its reader until the reader holds an event or the time is out.
     *
     * @return the event, or {@code null} when none arrived in time
     * @throws InterruptedException when the caller is interrupted, or the wait was cancelled with {@link EventQueue#cancelWaiting()}
     */
    public <E> E poll(Function<S, EventQueue<E>> queue, long timeoutMillis) throws InterruptedException {
        try (SyncWaiter<E> reader = new SyncWaiter<>("poll-reader")) {
            long ticket = ask(s -> queue.apply(s).take(reader.actor(), SyncWaiter.Slot::answer, SyncWaiter.Slot::cancel));
            return reader.await(timeoutMillis, () -> run(s -> queue.apply(s).abandon(ticket)));
        }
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
