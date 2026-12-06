package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.kernel.StateOwner;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * A clock and timers a test moves itself: each timer armed is kept until the test moves the clock past its time, which
 * tells its owner the message as the scheduler would have. Nothing waits for time to pass.
 */
final class ManualDelays implements Delays {

    /** One armed timer. */
    private record Armed(long dueAt, long millis, Runnable fire) { }

    private final AtomicLong now = new AtomicLong();
    private final List<Armed> armed = new CopyOnWriteArrayList<>();

    @Override
    public <S> void after(StateOwner<S> owner, long millis, Consumer<S> message) {
        armed.add(new Armed(now.get() + millis, millis, () -> owner.tell(message)));
    }

    @Override
    public long nowMillis() {
        return now.get();
    }

    /** @return the delays of the timers armed and not fired yet, in the order they were armed */
    List<Long> pending() {
        return armed.stream().map(Armed::millis).toList();
    }

    /**
     * Moves the clock by {@code millis} and fires the timers due by then, earliest first. What a fired timer's message arms
     * is armed when its owner handles it, after this returns; the test syncs and moves the clock again for those.
     */
    void advance(long millis) {
        long at = now.addAndGet(millis);
        List<Armed> due = armed.stream().filter(a -> a.dueAt() <= at)
                .sorted(Comparator.comparingLong(Armed::dueAt)).toList();
        for (Armed a : due) {
            if (armed.remove(a)) a.fire().run();
        }
    }
}
