package com.scivicslab.chatui.kernel;

import com.scivicslab.pojoactor.core.ActorRef;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link EventQueue} promises to a reader that is an actor and a continuation: the event is told to that actor once, the
 * reader that has waited longest gets it first, an abandoned or cancelled reader gets nothing more.
 */
class EventQueueTest {

    /** The reading actor's plain state: what it was told. */
    static final class Reader {
        final String name;
        final List<String> told = new ArrayList<>();

        Reader(String name) {
            this.name = name;
        }

        void got(String event) {
            told.add(event);
        }

        void cancelled() {
            told.add("cancelled");
        }
    }

    private static List<String> toldTo(ActorRef<Reader> reader) {
        return reader.ask(r -> List.copyOf(r.told)).join();   // after every tell sent before it
    }

    @Test
    void anEventOfferedToAWaitingReaderIsToldToItOnceAndNotQueued() {
        EventQueue<String> queue = new EventQueue<>();
        try (ActorRef<Reader> a = new ActorRef<>("eq-a", new Reader("a"))) {
            queue.take(a, Reader::got, Reader::cancelled);
            assertTrue(toldTo(a).isEmpty(), "no event yet: the reader waits");
            queue.offer("e1");
            assertEquals(List.of("e1"), toldTo(a));
            assertTrue(queue.isEmpty(), "the event went to the reader, not to the queue");
            queue.offer("e2");
            assertEquals(List.of("e1"), toldTo(a), "a reader is told one event per take");
            assertFalse(queue.isEmpty());
        }
    }

    @Test
    void anEventQueuedBeforeTheTakeIsToldAtOnceAndInOrder() {
        EventQueue<String> queue = new EventQueue<>();
        queue.offer("a");
        queue.offer("b");
        try (ActorRef<Reader> r = new ActorRef<>("eq-order", new Reader("r"))) {
            queue.take(r, Reader::got, Reader::cancelled);
            queue.take(r, Reader::got, Reader::cancelled);
            assertEquals(List.of("a", "b"), toldTo(r));
        }
    }

    @Test
    void theReaderThatWaitedLongestIsToldFirst() {
        EventQueue<String> queue = new EventQueue<>();
        try (ActorRef<Reader> first = new ActorRef<>("eq-first", new Reader("first"));
             ActorRef<Reader> second = new ActorRef<>("eq-second", new Reader("second"))) {
            queue.take(first, Reader::got, Reader::cancelled);
            queue.take(second, Reader::got, Reader::cancelled);
            queue.offer("x");
            queue.offer("y");
            assertEquals(List.of("x"), toldTo(first));
            assertEquals(List.of("y"), toldTo(second));
        }
    }

    @Test
    void anAbandonedReaderIsToldNothingAndTheEventGoesToTheNextOne() {
        EventQueue<String> queue = new EventQueue<>();
        try (ActorRef<Reader> gone = new ActorRef<>("eq-gone", new Reader("gone"));
             ActorRef<Reader> stays = new ActorRef<>("eq-stays", new Reader("stays"))) {
            long ticket = queue.take(gone, Reader::got, Reader::cancelled);
            queue.take(stays, Reader::got, Reader::cancelled);
            assertTrue(queue.abandon(ticket), "it was still waiting");
            assertFalse(queue.abandon(ticket), "a second abandon finds nothing");
            queue.offer("e");
            assertTrue(toldTo(gone).isEmpty());
            assertEquals(List.of("e"), toldTo(stays));
        }
    }

    @Test
    void abandonSaysThatTheEventWasAlreadyToldWhenTheReaderIsNoLongerWaiting() {
        EventQueue<String> queue = new EventQueue<>();
        try (ActorRef<Reader> r = new ActorRef<>("eq-late", new Reader("r"))) {
            long ticket = queue.take(r, Reader::got, Reader::cancelled);
            queue.offer("e");
            assertFalse(queue.abandon(ticket), "the event reached the reader first");
            assertEquals(List.of("e"), toldTo(r));
        }
    }

    @Test
    void anInterruptCancelsTheWaitingReadersAndTheReadersThatComeAfterUntilResume() {
        EventQueue<String> queue = new EventQueue<>();
        try (ActorRef<Reader> waiting = new ActorRef<>("eq-waiting", new Reader("waiting"));
             ActorRef<Reader> later = new ActorRef<>("eq-later", new Reader("later"))) {
            queue.take(waiting, Reader::got, Reader::cancelled);
            queue.interrupt();
            assertEquals(List.of("cancelled"), toldTo(waiting));
            queue.take(later, Reader::got, Reader::cancelled);
            assertEquals(List.of("cancelled"), toldTo(later), "an interrupt before the wait began is not lost");
            queue.resume();
            queue.take(later, Reader::got, Reader::cancelled);
            queue.offer("after");
            assertEquals(List.of("cancelled", "after"), toldTo(later));
        }
    }

    @Test
    void cancelWaitingEndsOnlyTheWaitsThereAreNow() {
        EventQueue<String> queue = new EventQueue<>();
        try (ActorRef<Reader> r = new ActorRef<>("eq-cancel", new Reader("r"))) {
            queue.take(r, Reader::got, Reader::cancelled);
            queue.cancelWaiting();
            queue.take(r, Reader::got, Reader::cancelled);
            queue.offer("e");
            assertEquals(List.of("cancelled", "e"), toldTo(r));
        }
    }
}
