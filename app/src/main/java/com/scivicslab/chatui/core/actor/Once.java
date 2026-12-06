package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.core.ActorClosedException;
import com.scivicslab.pojoactor.core.ActorRef;

import java.util.concurrent.CompletionException;
import java.util.function.Consumer;

/**
 * A continuation that runs at most once. A model call can be ended by the provider and, at the same
 * moment, by the tell that started it failing; the step must be continued by whichever comes first
 * and never twice. The one that comes first is decided by the order of two messages to a small actor
 * that holds the answer to "has it run"; no flag is shared between the threads.
 */
final class Once {

    /** The state of one continuation: whether it has been taken. */
    private static final class Taken {
        private boolean taken;

        boolean first() {
            boolean wasFirst = !taken;
            taken = true;
            return wasFirst;
        }
    }

    private Once() {}

    /** @return a consumer that passes only its first value to {@code then} and drops the rest */
    static <T> Consumer<T> of(Consumer<T> then) {
        ActorRef<Taken> guard = new ActorRef<>("once", new Taken());
        return value -> {
            boolean first;
            try {
                first = guard.ask(Taken::first).join();
            } catch (CompletionException | ActorClosedException closed) {
                return;   // the first one has already closed the guard
            }
            if (first) {
                guard.close();
                then.accept(value);
            }
        };
    }
}
