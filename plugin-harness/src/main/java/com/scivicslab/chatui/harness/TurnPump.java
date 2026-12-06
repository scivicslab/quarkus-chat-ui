package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.kernel.StateOwner;

import java.util.ArrayDeque;

/**
 * Hands the events of a CLI's turn (or run) to whoever is attached to the turn, one message at a time. It is a plain object
 * for one owner ({@link #create}): the events are told to it, the party that runs the turn is attached by a message, and the
 * end of the turn is the party's {@link Party#ended}. Nobody waits for the next event: there is no queue to poll and no
 * reader to park (AntiPattern {@code ProviderPollsItsRun_261206_oo01}).
 *
 * <p>Events that arrive while nobody is attached (a turn parked on calls, between its suspension and its resumption) are
 * kept in arrival order and delivered when the next party attaches.</p>
 *
 * <p>Two timers are messages to the owner ({@link Delays}): the settle time after a parked call (the calls the CLI makes
 * alongside it arrive within a moment and are handed over together, as one step's calls), and a long idle time after which
 * the attached party is asked whether the turn should end.</p>
 *
 * <p>The party's methods run as messages of this owner. They may tell this owner, and ask any other owner, but must never
 * ask this one: it would wait for itself.</p>
 */
final class TurnPump {

    /** Why a party was detached from the turn. */
    enum End {
        /** The party's {@link Party#event} said the event ends the turn. */
        LAST,
        /** No event came for the settle time after a parked call; or the party held an event back ({@link Step#HOLD}). */
        SETTLED,
        /** {@link #interrupt} was told, or another party was attached. */
        INTERRUPTED,
        /** The party's {@link Party#idle} said the turn should end. */
        IDLE
    }

    /** What one event does to the turn. */
    enum Step {
        /** The turn goes on. */
        GO_ON,
        /** The event was the turn's last. */
        LAST,
        /** The event is kept back for the next party, and this one is detached as {@link End#SETTLED}. */
        HOLD
    }

    /** The party that runs a turn. */
    interface Party {
        /** Gets one event of the turn, in the order they happened, and says what it does to the turn. */
        Step event(StreamEvent event);

        /** The pump has detached this party. */
        void ended(End how);

        /** No event has come for the idle time while attached. @return whether the turn should end ({@link End#IDLE}) */
        default boolean idle() { return false; }

        /**
         * @return whether a parked call ends this party's turn once the settle time passes without another event; a party
         *         that answers the calls itself, or drains a turn nobody parks, does not settle
         */
        default boolean settles() { return true; }
    }

    private final long settleMillis;
    private final long idleMillis;
    private final Delays delays;
    private final ArrayDeque<StreamEvent> buffered = new ArrayDeque<>();
    private StateOwner<TurnPump> self;
    private Party attached;
    /** Counted up at each attach and detach: a timer of an earlier attachment sees it and does nothing. */
    private long generation;
    private boolean settling;
    private long settleToken;
    private long lastEventAt;

    private TurnPump(long settleMillis, long idleMillis, Delays delays) {
        this.settleMillis = settleMillis;
        this.idleMillis = idleMillis;
        this.delays = delays;
    }

    /**
     * @param name         the owner's name, for logs
     * @param settleMillis how long after a parked call the CLI's other calls are waited for
     * @param idleMillis   how long without an event before {@link Party#idle}; 0 for never
     * @param delays       how the timers are armed
     * @return the pump's owner
     */
    static StateOwner<TurnPump> create(String name, long settleMillis, long idleMillis, Delays delays) {
        TurnPump pump = new TurnPump(settleMillis, idleMillis, delays);
        StateOwner<TurnPump> owner = new StateOwner<>(name, pump);
        pump.self = owner;
        return owner;
    }

    /** Attaches {@code party} and delivers the events kept for it. A party attached before is ended as interrupted. */
    void attach(Party party) {
        finish(End.INTERRUPTED);
        attached = party;
        settling = false;
        long attachment = ++generation;
        lastEventAt = delays.nowMillis();
        armIdle(attachment, idleMillis);
        while (attached == party && !buffered.isEmpty()) handle(buffered.pollFirst());
    }

    /** One event of the turn. */
    void offer(StreamEvent event) {
        if (attached == null) buffered.addLast(event);
        else handle(event);
    }

    /** Drops the events kept for a party that has not attached yet. */
    void forget() {
        buffered.clear();
    }

    /** @return whether events are kept for the next party */
    boolean hasBuffered() {
        return !buffered.isEmpty();
    }

    /** @return whether a party is attached */
    boolean isAttached() {
        return attached != null;
    }

    /** Ends the attached party's turn as interrupted; with nobody attached it does nothing. */
    void interrupt() {
        finish(End.INTERRUPTED);
    }

    /** The settle timer's message. */
    void settled(long token) {
        if (attached != null && settling && token == settleToken) finish(End.SETTLED);
    }

    /** The idle timer's message. */
    void idleTick(long attachment) {
        Party party = attached;
        if (party == null || attachment != generation) return;
        long quietMillis = delays.nowMillis() - lastEventAt;
        if (quietMillis < idleMillis) {
            armIdle(attachment, idleMillis - quietMillis);
            return;
        }
        lastEventAt = delays.nowMillis();
        if (party.idle()) {
            if (attached == party) finish(End.IDLE);
        } else if (attached == party && attachment == generation) {
            armIdle(attachment, idleMillis);
        }
    }

    private void handle(StreamEvent event) {
        lastEventAt = delays.nowMillis();
        Party party = attached;
        Step step = party.event(event);
        if (attached != party) return;
        switch (step) {
            case LAST -> finish(End.LAST);
            case HOLD -> {
                buffered.addFirst(event);
                finish(End.SETTLED);
            }
            case GO_ON -> {
                if (party.settles() && (settling || StreamEvent.PARKED_CALL.equals(event.type()))) {
                    settling = true;
                    long token = ++settleToken;
                    delays.after(self, settleMillis, p -> p.settled(token));
                }
            }
        }
    }

    private void finish(End how) {
        Party party = attached;
        if (party == null) return;
        attached = null;
        settling = false;
        generation++;
        party.ended(how);
    }

    private void armIdle(long attachment, long delayMillis) {
        if (idleMillis <= 0) return;
        delays.after(self, Math.max(delayMillis, 1), p -> p.idleTick(attachment));
    }
}
