package com.scivicslab.chatui.audittrail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;

import org.junit.jupiter.api.Test;

import com.scivicslab.chatui.core.iolog.ActorBackedLogStore;
import com.scivicslab.chatui.core.iolog.IoLogStore;
import com.scivicslab.turingworkflow.plugins.logdb.DistributedLogStore;

import jakarta.ws.rs.core.Response;

/** After the store's actor has stopped, {@code /api/sessions} answers 503 with the reason, not an empty list or a 500. */
class SessionsStoppedStoreTest {

    @Test
    void sessionsAnswers503WithTheStopTimeAndCauseAfterTheActorStopped() throws Exception {
        DistributedLogStore plain = (DistributedLogStore) Proxy.newProxyInstance(
                DistributedLogStore.class.getClassLoader(), new Class<?>[] {DistributedLogStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("listSessions")) throw new OutOfMemoryError("Java heap space");
                    return null;
                });
        ActorBackedLogStore store = new ActorBackedLogStore(plain);
        try {
            try { store.listSessions(1); } catch (Throwable expected) { /* kills the actor */ }
            SessionsResource resource = new SessionsResource();
            resource.ioLog = new IoLogStore() {
                @Override public DistributedLogStore store() { return store; }
            };
            Object answer = resource.sessions(null);
            Response r = assertInstanceOf(Response.class, answer, "the answer must be a Response, was " + answer);
            assertEquals(503, r.getStatus());
            String body = String.valueOf(r.getEntity());
            assertTrue(body.contains("I/O log store stopped at"), body);
            assertTrue(body.contains("OutOfMemoryError"), body);
            assertTrue(body.contains("Restart chat-ui"), body);
        } finally {
            try { store.close(); } catch (Throwable ignored) { }
        }
    }
}
