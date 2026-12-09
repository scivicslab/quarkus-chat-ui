package com.scivicslab.chatui.core.iolog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;

import com.scivicslab.turingworkflow.plugins.logdb.DistributedLogStore;

/**
 * When the store's actor stops (an {@code Error} inside it ends its message loop), every later call says so: it names
 * the time and the cause of the stop, and the stop is logged once at SEVERE, not once per call.
 */
class ActorBackedLogStoreTest {

    /** A store whose first read dies with an Error, as a real read does when it runs out of memory. */
    private static DistributedLogStore storeThatRunsOutOfMemory() {
        InvocationHandler h = (proxy, method, args) -> {
            if (method.getName().equals("listSessions")) throw new OutOfMemoryError("Java heap space");
            if (method.getName().equals("close")) return null;
            return null;
        };
        return (DistributedLogStore) Proxy.newProxyInstance(DistributedLogStore.class.getClassLoader(),
                new Class<?>[] {DistributedLogStore.class}, h);
    }

    @Test
    void aCallAfterTheStopNamesTheTimeAndTheCauseAndTheStopIsLoggedOnce() throws Exception {
        List<LogRecord> severe = new CopyOnWriteArrayList<>();
        Handler spy = new Handler() {
            @Override public void publish(LogRecord r) { if (r.getLevel().intValue() >= Level.SEVERE.intValue()) severe.add(r); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        Logger.getLogger("").addHandler(spy);
        ActorBackedLogStore store = new ActorBackedLogStore(storeThatRunsOutOfMemory());
        try {
            try { store.listSessions(10); } catch (Throwable expected) { /* the call that kills the actor */ }
            String first = messageOfCall(store);
            String second = messageOfCall(store);
            assertTrue(first.contains("stopped at"), first);
            assertTrue(first.contains("OutOfMemoryError"), first);
            assertEquals(first, second, "the stop is recorded once; every call reports the same");
            assertEquals(1, severe.stream().filter(r -> String.valueOf(r.getMessage()).contains("I/O log")).count(),
                    "one SEVERE line for the stop, not one per call: " + severe.stream().map(LogRecord::getMessage).toList());
        } finally {
            Logger.getLogger("").removeHandler(spy);
            try { store.close(); } catch (Throwable ignored) { }
        }
    }

    private static String messageOfCall(ActorBackedLogStore store) {
        try {
            store.listSessions(10);
            return "no exception";
        } catch (RuntimeException e) {
            return String.valueOf(e.getMessage());
        }
    }
}
