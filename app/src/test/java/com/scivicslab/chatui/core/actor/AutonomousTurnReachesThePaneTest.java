package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.agent.ToolSet;
import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.chatui.plugin.LlmProviderFactory;
import com.scivicslab.chatui.plugin.ProviderChoice;
import com.scivicslab.chatui.plugin.ProviderCreationContext;
import com.scivicslab.chatui.testing.Waits;
import com.scivicslab.pojoactor.core.ActorRef;
import io.smallrye.mutiny.helpers.test.AssertSubscriber;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure unit test: in a conversation made the way the application makes it, a turn the provider started by itself is sent
 * to the browser's stream, between a "busy" and an "idle" status.
 */
class AutonomousTurnReachesThePaneTest {

    /** A provider kind whose provider holds one turn of its own. */
    private static final class SelfStartingFactory implements LlmProviderFactory {
        final AtomicBoolean pending = new AtomicBoolean(true);

        @Override public String kind() { return "self-starting"; }
        @Override public List<ProviderChoice> choices() {
            return List.of(new ProviderChoice("self-starting", ToolSet.HARNESS, "Self-starting"));
        }
        @Override public LlmProvider create(ProviderCreationContext ctx) {
            return new LlmProvider() {
                @Override public String id() { return "self-starting"; }
                @Override public String displayName() { return "Self-starting"; }
                @Override public List<ModelEntry> getAvailableModels() { return List.of(); }
                @Override public String getCurrentModel() { return "fake-model"; }
                @Override public void setModel(String model) {}
                @Override public void cancel() {}
                @Override public void sendPrompt(String p, String m, Consumer<ChatEvent> e, ProviderContext c) {}
                @Override public boolean supportsAutonomousEvents() { return true; }
                @Override public boolean hasAutonomousActivity() { return pending.get(); }
                @Override public boolean drainAutonomousActivity(Consumer<ChatEvent> emitter) {
                    if (!pending.compareAndSet(true, false)) return false;
                    emitter.accept(ChatEvent.delta("the background job finished"));
                    emitter.accept(ChatEvent.result(null, 0, 0));
                    return true;
                }
            };
        }
    }

    @Test
    void theTurnIsSentToTheBrowsersStream() {
        ChatUiActorSystem system = new ChatUiActorSystem();
        system.init();
        system.getPluginRegistry().register(new SelfStartingFactory());
        system.createChat("project1", "01");
        AssertSubscriber<String> browser = system.getSseConnection("project1", "01")
                .ask(s -> s.openStream(null)).join().subscribe().withSubscriber(AssertSubscriber.create(Long.MAX_VALUE));
        system.setProvider("project1", "01", "self-starting", ToolSet.HARNESS);

        ActorRef<ChatSession> session = system.getChatSession("project1", "01").asChatSessionRef();
        session.tell(c -> c.pollAutonomousActivity(session));

        Waits.until(50, 5_000, () -> indexOf(browser, "\"busy\":false") >= 0);
        int busy = indexOf(browser, "\"busy\":true");
        int text = indexOf(browser, "\"type\":\"delta\"");
        int idle = indexOf(browser, "\"busy\":false");
        assertTrue(busy >= 0 && busy < text && text < idle, "events: " + browser.getItems());
        assertTrue(browser.getItems().get(text).contains("the background job finished"));
    }

    private static int indexOf(AssertSubscriber<String> browser, String part) {
        List<String> items = List.copyOf(browser.getItems());
        for (int i = 0; i < items.size(); i++) if (items.get(i).contains(part)) return i;
        return -1;
    }
}
