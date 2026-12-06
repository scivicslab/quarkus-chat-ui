package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.kernel.StateOwner;

import java.util.function.Consumer;

/**
 * How the harness arms its timers, and the clock they run by: each timer is a message to an owner after a delay. The
 * harness uses {@link #SCHEDULED}; a test hands in its own, whose clock moves and whose timers fire when the test says.
 */
interface Delays {

    /** Has {@code owner} run {@code message} after {@code millis}. */
    <S> void after(StateOwner<S> owner, long millis, Consumer<S> message);

    /** @return the time on the clock these timers run by, in milliseconds from an arbitrary origin */
    long nowMillis();

    /** The owner's own {@link StateOwner#tellAfter}, on the monotonic clock. */
    Delays SCHEDULED = new Delays() {
        @Override
        public <S> void after(StateOwner<S> owner, long millis, Consumer<S> message) {
            owner.tellAfter(millis, message);
        }

        @Override
        public long nowMillis() {
            return System.nanoTime() / 1_000_000;
        }
    };
}
