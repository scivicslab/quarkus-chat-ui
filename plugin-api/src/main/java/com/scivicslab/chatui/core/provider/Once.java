package com.scivicslab.chatui.core.provider;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * A continuation that runs at most once. A model call can be ended by the provider and, at the same
 * moment, by the tell that started it failing; the step must be continued by whichever comes first
 * and never twice.
 */
public final class Once {

    private Once() {}

    /** @return a consumer that passes only its first value to {@code then} and drops the rest */
    public static <T> Consumer<T> of(Consumer<T> then) {
        AtomicBoolean used = new AtomicBoolean();
        return value -> {
            if (used.compareAndSet(false, true)) then.accept(value);
        };
    }
}
