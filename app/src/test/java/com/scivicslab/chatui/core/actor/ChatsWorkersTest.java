package com.scivicslab.chatui.core.actor;

import com.scivicslab.turingworkflow.workflow.IIActorSystem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A Workflow row sends to or removes only the conversation's own workers
 * ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}).
 */
class ChatsWorkersTest {

    private final IIActorSystem system = new IIActorSystem("chats-workers-test");

    /** Conversation p/chat-1 has one worker, p/chat-2; q/chat-2 also answers to chat-1, in another project. */
    private static ConversationControls controls() {
        return (ConversationControls) Proxy.newProxyInstance(ConversationControls.class.getClassLoader(),
                new Class<?>[] {ConversationControls.class}, (proxy, method, args) -> {
                    if (method.getName().equals("superiorOf")) return "2".equals(args[1]) ? "1" : null;
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    @AfterEach
    void close() {
        system.terminate();
    }

    @Test
    void aConversationThatIsNotAWorkerIsRefused() {
        Chats chats = new Chats(system, null, null, controls());

        IllegalStateException asked = assertThrows(IllegalStateException.class,
                () -> chats.askWorker("p/chat-1", "3", "hi", "w"));
        assertEquals("refused — p/chat-3 is not a worker of p/chat-1", asked.getMessage());

        IllegalStateException removed = assertThrows(IllegalStateException.class,
                () -> chats.removeWorker("p/chat-1", "chat-3"));
        assertEquals("refused — p/chat-3 is not a worker of p/chat-1", removed.getMessage());
    }

    @Test
    void aWorkerOfTheSameIdInAnotherProjectIsRefused() {
        Chats chats = new Chats(system, null, null, controls());

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> chats.removeWorker("p/chat-1", "q/chat-2"));
        assertEquals("refused — q/chat-2 is not a worker of p/chat-1", e.getMessage());
    }

    @Test
    void withNoWayToKnowWorkersEveryWorkerIsRefused() {
        Chats chats = new Chats(system, null, null);

        assertThrows(IllegalStateException.class, () -> chats.askWorker("p/chat-1", "2", "hi", "w"));
        IllegalStateException added = assertThrows(IllegalStateException.class,
                () -> chats.addWorker("p/chat-1", "", ""));
        assertEquals("workers cannot be made here", added.getMessage());
    }
}
