package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The request for an answer in text (made when a limit is reached) is worded to end in a report, and when its reply is
 * empty or a tool call, it is made again once with the start of the report already written
 * ({@code FinalRequestAnsweredInText_261129_oo01}).
 */
class ChatSessionFinalRequestRetryTest {

    /** What a request is: its number from 1, whether it must be text, and the start of the reply it carries. */
    private record Request(int n, boolean textOnly, String prefill) {}

    private interface Script { String reply(Request r); }

    private static final class Provider implements LlmProvider {
        final List<String> prompts = new ArrayList<>();
        final List<Boolean> textOnly = new ArrayList<>();
        final List<String> prefills = new ArrayList<>();
        private final Script script;
        private final Runnable onRequest;

        Provider(Script script, Runnable onRequest) { this.script = script; this.onRequest = onRequest; }

        @Override public String id() { return "fake"; }
        @Override public String displayName() { return "Fake"; }
        @Override public List<ModelEntry> getAvailableModels() { return List.of(); }
        @Override public String getCurrentModel() { return "fake-model"; }
        @Override public void setModel(String model) {}
        @Override public void cancel() {}
        @Override public boolean takesStepBudget() { return true; }

        @Override
        public void sendPrompt(String prompt, String model, Consumer<ChatEvent> emitter, ProviderContext ctx) {
            prompts.add(prompt);
            textOnly.add(ctx.noToolCalls());
            prefills.add(ctx.prefill());
            onRequest.run();
            String reply = script.reply(new Request(prompts.size(), ctx.noToolCalls(), ctx.prefill()));
            if (reply != null && !reply.isEmpty()) emitter.accept(ChatEvent.delta(reply));
            emitter.accept(ChatEvent.result(null, 0, 0));
        }
    }

    /** A call to a different file each time, so that no run of identical calls ends the turn. */
    private static String call(int n) {
        return "<invoke name=\"read\">\n<parameter name=\"path\">no-such-file-" + n + "</parameter>\n</invoke>";
    }

    private record Outcome(Provider provider, String answer, String ending) {}

    private static Outcome runTurn(Provider provider, int stepLimit, int timeLimitMinutes, AtomicLong clock) {
        IIActorSystem system = new IIActorSystem("chat-session-final-request-retry-test");
        ChatSessionIIAR iiar = new ChatSessionIIAR("chat", provider, Optional.empty(), null, system);
        system.addIIActor(iiar);
        ActorRef<LlmProvider> providerRef = iiar.<LlmProvider>createChild(iiar.getName() + ".provider", provider);
        iiar.tellNow(a -> {
            ChatSession c = (ChatSession) a;
            c.setProviderName(providerRef.getName());
            c.setStepLimit(stepLimit);
            c.setTimeLimitMinutes(timeLimitMinutes);
            if (clock != null) c.setClock(clock::get);
        }).join();
        ActorRef<ChatSession> chatRef = iiar.asChatSessionRef();
        String[] result = new String[2];
        chatRef.tellNow(c -> {
            c.start("find something", null, event -> {}, chatRef, new CompletableFuture<>(), "key", false);
            c.runUntilEnd();
            result[0] = c.getCompletedResult("key");
            result[1] = c.getCompletedEnding("key");
        }).join();
        return new Outcome(provider, result[0], result[1]);
    }

    /** Calls a tool at every step; at the request that must be text, and at the one made again, {@code atTheCap} and {@code afterwards} say what it writes. */
    private static Provider stepLimitTurn(String atTheCap, String afterwards) {
        return new Provider(r -> r.prefill() != null ? afterwards : r.textOnly() ? atTheCap : call(r.n()), () -> {});
    }

    @Test
    void aToolCallWrittenAsTextIsAskedAgainOnceWithTheStartOfTheReportAndTheReportIsTheAnswer() {
        Outcome o = runTurn(stepLimitTurn(call(99), "nothing is left; the files are missing."), 5, 0, null);

        assertEquals(7, o.provider().prompts.size(), "five steps, the request for text, and it made again");
        assertEquals(Arrays.asList(null, null, null, null, null, null, "Report: "), o.provider().prefills);
        assertEquals(List.of(false, false, false, false, false, true, true), o.provider().textOnly,
                "the second request keeps the tool choice none");
        assertEquals("Report: nothing is left; the files are missing.", o.answer());
        assertEquals("[ended: step-limit; model calls: 7; tool calls: 5]", o.ending());
    }

    @Test
    void anEmptyReplyIsAskedAgainOnceToo() {
        Outcome o = runTurn(stepLimitTurn("", "Found two files."), 5, 0, null);

        assertEquals(7, o.provider().prompts.size());
        assertEquals("Report: ", o.provider().prefills.get(6));
        assertEquals("Report: Found two files.", o.answer());
    }

    @Test
    void ifTheSecondReplyIsAToolCallAgainTheAnswerSaysSoAndNoThirdRequestIsMade() {
        Outcome o = runTurn(stepLimitTurn(call(98), call(99)), 5, 0, null);

        assertEquals(7, o.provider().prompts.size(), "one more request, not two");
        assertEquals("The step limit of 5 was reached and the model returned a tool call instead of an answer", o.answer());
        assertEquals("[ended: step-limit; model calls: 7; tool calls: 5]", o.ending());
    }

    @Test
    void ifTheSecondReplyIsEmptyTheAnswerKeepsTheWordsForNoAnswer() {
        Outcome o = runTurn(stepLimitTurn("", ""), 5, 0, null);

        assertEquals(7, o.provider().prompts.size());
        assertEquals("The step limit of 5 was reached and the model gave no answer", o.answer());
    }

    @Test
    void aReplyThatIsTextAtTheFirstRequestIsTheAnswerAndNothingIsMadeAgain() {
        Outcome o = runTurn(stepLimitTurn("Found nothing; the files are missing.", "unused"), 5, 0, null);

        assertEquals(6, o.provider().prompts.size());
        assertFalse(o.provider().prefills.stream().anyMatch(p -> p != null), "no start of a reply was sent");
        assertEquals("Found nothing; the files are missing.", o.answer());
    }

    @Test
    void theTimeLimitRequestSaysTheTimeIsUpAndAsksForAReportInPlainText() {
        AtomicLong clock = new AtomicLong();
        Provider provider = new Provider(r -> r.prefill() != null ? "Four minutes of reading." : r.textOnly() ? call(77) : call(r.n()),
                () -> clock.addAndGet(4 * 60_000L));
        Outcome o = runTurn(provider, 100, 10, clock);

        String last = provider.prompts.get(3);
        assertTrue(last.contains("The time is up: you reached the time limit of 10 minutes."), last);
        assertTrue(last.contains("Do not call any tool and do not write a tool call."), last);
        assertTrue(last.contains("starting with \"Report:\""), last);
        assertEquals("Report: Four minutes of reading.", o.answer());
        assertEquals("[ended: time-limit; model calls: 5; tool calls: 3]", o.ending());
    }

    @Test
    void theStepLimitRequestHasTheSameEnding() {
        Outcome o = runTurn(stepLimitTurn("Done.", "unused"), 5, 0, null);

        String last = o.provider().prompts.get(5);
        assertTrue(last.contains("You reached the step limit of 5."), last);
        assertTrue(last.contains("Do not call any tool and do not write a tool call."), last);
        assertTrue(last.contains("starting with \"Report:\""), last);
    }

    @Test
    void theRepeatedCallRequestHasTheSameEndingAndIsAskedAgainToo() {
        String same = "<invoke name=\"read\">\n<parameter name=\"path\">no-such-file-for-this-test</parameter>\n</invoke>";
        Provider provider = new Provider(r -> r.prefill() != null ? "I kept reading the same file." : r.textOnly() ? same : same, () -> {});
        Outcome o = runTurn(provider, 100, 0, null);

        String last = provider.prompts.get(3);
        assertTrue(last.contains("so no further call is run."), last);
        assertTrue(last.contains("Do not call any tool and do not write a tool call."), last);
        assertEquals("Report: I kept reading the same file.", o.answer());
        assertEquals("Report: ", provider.prefills.get(provider.prefills.size() - 1));
    }
}
