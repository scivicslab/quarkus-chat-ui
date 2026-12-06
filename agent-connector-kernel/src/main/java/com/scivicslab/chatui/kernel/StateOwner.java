package com.scivicslab.chatui.kernel;

import com.scivicslab.pojoactor.core.ActorClosedException;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.scheduler.Scheduler;

import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The handle to state that one actor owns: the state is a plain object, every use of it is a message, and any thread may send one.
 * {@link #run} and {@link #ask} are answered after every message sent before them; {@link #tell} and {@link #tellAfter} do not
 * wait. {@link #run} and {@link #ask} must not be sent from a message of the same owner: the owner would wait for itself.
 *
 * @param <S> the plain state
 */
public final class StateOwner<S> implements AutoCloseable {

    /** Fires every owner's {@link #tellAfter}; its tick threads are virtual and only hand the change to the owner. */
    private static final Scheduler TIMERS = new Scheduler(1);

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
     * Has the owner change the state after {@code delayMillis}; the caller does not wait. The change is a message to the
     * owner like any {@link #tell}, sent by the one {@link Scheduler} every owner shares, so a timer needs no thread of its
     * own. A timer cannot be taken back: a change that may come too late carries a token and checks it against the state.
     * A change whose time comes after {@link #close()} is dropped. An owner that is about to close withdraws the timers still
     * pending with {@link #cancelTimer}, so that the scheduler never sends to a closed actor.
     *
     * @return what to give {@link #cancelTimer}
     */
    public String tellAfter(long delayMillis, Consumer<S> change) {
        return TIMERS.scheduleOnce(owner.getName() + "-after-" + UUID.randomUUID(), owner, change,
                Math.max(delayMillis, 0), TimeUnit.MILLISECONDS);
    }

    /** Withdraws a timer that has not fired; harmless when it has, or when {@code timer} is null. */
    public static void cancelTimer(String timer) {
        if (timer != null) TIMERS.cancelTask(timer);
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
