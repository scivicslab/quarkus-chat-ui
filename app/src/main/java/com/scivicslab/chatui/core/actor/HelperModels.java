package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.core.provider.OneOffCall;
import com.scivicslab.chatui.core.provider.OneOffRequest;
import com.scivicslab.pojoactor.core.ActorRef;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Asks the model that does the helpers' work: translating, narrating a turn, suggesting prompts and checking an answer
 * for a promise ({@code ProjectDefaultAndHelperModel_261228_oo01}). Which model that is, each project says; a project
 * that says nothing (Auto) gets the first local model, and the first other provider that can do the work only where no
 * local model has been found, so that what a conversation says is not sent outside without having been chosen.
 *
 * <p>Each provider kind has one provider for this, an actor of its own apart from every conversation's, so a helper
 * neither waits for a running turn nor enters its history. A plain object: the actors are handed in.</p>
 */
final class HelperModels {

    /** What a helper's call came to: the reply, or {@code null} when it failed, and the model that was asked. */
    record Answer(String text, String model) {
        private static final Answer NO_MODEL = new Answer(null, null);
    }

    private final String localKind;
    private final Supplier<List<String>> kinds;
    private final Function<String, ActorRef<LlmProvider>> providers;

    /**
     * @param localKind the kind whose models run on this site's own servers; Auto asks it first
     * @param kinds     the provider kinds this instance has
     * @param providers the helper provider of a kind
     */
    HelperModels(String localKind, Supplier<List<String>> kinds, Function<String, ActorRef<LlmProvider>> providers) {
        this.localKind = localKind;
        this.kinds = kinds;
        this.providers = providers;
    }

    /**
     * Asks for something a person waits for, on the provider's actor, so one such question runs at a time.
     *
     * @param chosen the project's Helper model, or {@code null} for Auto
     */
    Answer ask(ModelChoice chosen, OneOffRequest request, Duration limit) throws Exception {
        for (String kind : kindsToAsk(chosen)) {
            Answer answer = providers.apply(kind).ask(p -> {
                OneOffCall call = p.prepareOneOff(requestTo(chosen, request));
                return call == null ? null : new Answer(call.run().get(), call.model());
            }).get(limit.toMillis(), TimeUnit.MILLISECONDS);
            if (answer != null) return answer;
        }
        return Answer.NO_MODEL;
    }

    /**
     * Asks for something nobody waits for. The wait is the caller's own, however long the job queue makes it: the
     * provider's actor only prepares the call and stays free for {@link #ask}.
     */
    Answer askInBackground(ModelChoice chosen, OneOffRequest request) throws Exception {
        for (String kind : kindsToAsk(chosen)) {
            OneOffCall call = providers.apply(kind).ask(p -> p.prepareOneOff(requestTo(chosen, request))).get();
            if (call != null) return new Answer(call.run().get(), call.model());
        }
        return Answer.NO_MODEL;
    }

    /** @return the model Auto stands for now, or {@code null} when this instance has none for the helpers */
    ModelChoice auto() throws Exception {
        for (String kind : kindsToAsk(null)) {
            // askNow: a helper's call may hold the mailbox, and choosing the model does not wait for it.
            OneOffCall call = providers.apply(kind).askNow(p -> p.prepareOneOff(OneOffRequest.waitedFor("")))
                    .get(20, TimeUnit.SECONDS);
            if (call != null) return new ModelChoice(kind, call.model());
        }
        return null;
    }

    /** A chosen model is the only one asked: another one never takes its place unseen. */
    private List<String> kindsToAsk(ModelChoice chosen) {
        if (chosen != null) return List.of(chosen.kind());
        return kinds.get().stream().sorted(java.util.Comparator.comparing(k -> !localKind.equals(k))).toList();
    }

    private static OneOffRequest requestTo(ModelChoice chosen, OneOffRequest request) {
        return chosen == null ? request : request.to(chosen.model());
    }
}
