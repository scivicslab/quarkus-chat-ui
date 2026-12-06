package com.scivicslab.chatui.core.provider;

import com.scivicslab.chatui.core.rest.ChatEvent;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * SPI for LLM backend providers.
 *
 * <p>Each provider handles prompt dispatch, model listing, and lifecycle management.
 * The {@link #sendPrompt} method is always called from a virtual thread so blocking is allowed.</p>
 */
public interface LlmProvider {

    /** Unique provider identifier used in config (e.g., "claude", "codex", "openai-compat"). */
    String id();

    /** Human-readable display name (e.g., "Claude", "Codex", "Local LLM"). */
    String displayName();

    /** Returns the list of available models for this provider. */
    List<ModelEntry> getAvailableModels();

    /** Returns the currently selected model name. */
    String getCurrentModel();

    /** Sets the current model. */
    void setModel(String model);

    /**
     * Sends a prompt and streams events to the emitter.
     *
     * <p>This method is blocking. It is called via {@code providerRef.tellNow(p -> p.sendPromptThen(...))},
     * which runs it on a virtual thread of its own: the wait for the model's bytes holds no real thread, and the
     * provider actor's mailbox stays free (a cancel, a tool call parked for the conversation).</p>
     *
     * @param prompt  user prompt text
     * @param model   model name to use
     * @param emitter callback for streaming ChatEvents (delta, result, error, thinking, etc.)
     * @param ctx     per-request context (api key, images, activity callback)
     */
    void sendPrompt(String prompt, String model, Consumer<ChatEvent> emitter, ProviderContext ctx);

    /**
     * Sends a prompt as {@link #sendPrompt} does, and tells {@code ended} how it ended instead of returning at its end.
     *
     * <p>This is the form the conversation's agent loop uses: the loop's step waits for nothing, and the provider's own
     * end of the request reaches it as a message ({@code AntiPattern ProviderPollsItsRun_261206_oo01}). A provider whose
     * request ends later than this call returns (a CLI that streams its turn) overrides it and calls {@code ended} when
     * the turn ends, from whatever thread that happens on. The default suits a provider whose request is one blocking
     * call: it runs {@link #sendPrompt} and tells {@code ended} when that returns, so it must be called off the actor's
     * mailbox ({@code tellNow}), as {@link #sendPrompt} is.</p>
     *
     * <p>{@code ended} is told once.</p>
     *
     * @param prompt  user prompt text
     * @param model   model name to use
     * @param emitter callback for streaming ChatEvents
     * @param ctx     per-request context
     * @param ended   told {@code null} when the request ended, or why it could not finish
     */
    default void sendPromptThen(String prompt, String model, Consumer<ChatEvent> emitter, ProviderContext ctx,
                                Consumer<Throwable> ended) {
        try {
            sendPrompt(prompt, model, emitter, ctx);
        } catch (RuntimeException | Error failure) {
            ended.accept(failure);
            return;
        }
        ended.accept(null);
    }

    /** Cancels the currently running request. */
    void cancel();

    // ---- Optional features with default no-op implementations ----

    /**
     * Text the conversation puts before everything else in a turn's first prompt
     * ({@code HarnessPrefaceAndToolSplit_260912_oo01}). What a provider needs the model told about
     * itself is the provider's knowledge: a CLI harness says that its own tools stay usable and how
     * to reach them, a plain model needs nothing. Ends with a blank line when non-empty.
     *
     * @return the preface, or {@code ""} for none
     */
    default String promptPreface() { return ""; }

    /**
     * How many tokens this provider's model takes in one request, as its own server reports it; {@code -1} when the
     * provider does not know (a CLI harness: the Tokens tab then reads its configured table of limits).
     */
    default int contextWindowTokens() { return -1; }

    /**
     * Like {@link #contextWindowTokens()}, for a named model, so a model list can show each entry's window.
     * A provider that knows only its current model reports that one and {@code -1} for the others.
     */
    default int contextWindowTokens(String model) {
        return model != null && model.equals(getCurrentModel()) ? contextWindowTokens() : -1;
    }


    /**
     * Sets what the conversation asks the server to sample at, where that means anything.
     *
     * <p>A number is a property of the conversation, like the model: two conversations of one
     * instance may want different ones, and a batch that is being compared between prompt versions
     * wants the same one every run ({@code ConversationTemperature_260914_oo01}). Providers that
     * drive a CLI harness have no such setting and ignore it.</p>
     *
     * @param temperature what to sample at, or {@code null} to ask for nothing and leave the
     *                    server on its own default
     */
    default void setTemperature(Double temperature) { }

    /** @return what this conversation asks to sample at, or {@code null} when it asks for nothing */
    default Double getTemperature() { return null; }

    /** Returns the current session ID, or null if not applicable (e.g., HTTP-based providers). */
    default String getSessionId() { return null; }

    /**
     * Sets how hard the provider should work on one answer, where it has such a setting.
     *
     * <p>A harness passes this to its command line ({@code --effort}); a plain LLM has nothing of
     * the kind and leaves it alone. Already a field of {@code CliConfig}, with no way in from the
     * outside until now ({@code ThinkingAndEffortAreConversationSettings_260917_oo01}).</p>
     *
     * @param effort what the harness calls its levels, or {@code null} for the harness's own
     */
    default void setEffort(String effort) { }

    /** @return the effort this provider was told to use, or {@code null} when it has none */
    default String getEffort() { return null; }

    /**
     * Forgets the conversation so far, so the next prompt is built from nothing.
     *
     * <p>A conversation keeps two histories: the one the screen and the record show, and the one
     * the next request is built from. Emptying the first without the second leaves a conversation
     * that looks new and answers from memory -- which is what a judging conversation did, returning
     * for the seventh rule the verdict it had written for the third
     * ({@code ForgetTheConversationOnBothSides_260917_oo01}).</p>
     *
     * <p>Default no-op: a provider whose context lives in another process has nothing to empty
     * here.</p>
     */
    default void clearHistory() { }

    /**
     * The {@code messages} array the next request is built from, as a JSON array text
     * ({@code RequestMessagesControl_261018_oo01}).
     *
     * @return the array, or {@code null} for a provider that keeps no such history
     */
    default String requestMessagesJson() { return null; }

    /**
     * Replaces the whole array the next request is built from.
     *
     * @param json a JSON array of {@code {"role","content"}} messages
     * @return {@code null} when replaced, otherwise why it was refused (nothing is changed then)
     */
    default String replaceRequestMessages(String json) {
        return "this provider keeps no request history";
    }

    /**
     * Calls the model once with exactly the given messages, outside the conversation: nothing is
     * added to the history, no event is emitted, and the conversation's other settings are only
     * the defaults for {@code model} and {@code noThink}.
     *
     * @param messagesJson a JSON array of {@code {"role","content"}} messages
     * @param model        the model to call, or {@code null} for the conversation's model
     * @param noThink      whether to disable thinking, or {@code null} for the default
     */
    default OneShotReply completeFromMessages(String messagesJson, String model, Boolean noThink) {
        return OneShotReply.refused("this provider cannot complete from given messages");
    }

    /**
     * Replaces the messages a just-finished turn added to this provider's conversation history
     * with the two that a later turn can still use: what was asked, and what was answered
     * ({@code TurnResourceLimits_260830_oo01}).
     *
     * <p>An agent loop calls {@code sendPrompt} once per step, and every one of those calls adds
     * the step's prompt — tool observations included — to the history. Those observations are
     * needed while the turn runs, since that history is where a later step sees what an earlier
     * step found; they are of no use afterwards, and they push earlier turns out of a
     * fixed-size history. Providers that keep no history do nothing.</p>
     *
     * @param question the prompt the turn started from
     * @param answer   the turn's final answer, or {@code null} if it produced none
     */
    default void collapseTurn(String question, String answer) { }

    /**
     * As {@link #collapseTurn(String, String)}, saying whether the turn ended without a plain-text answer of its own
     * (cancelled, out of steps, or stopped for repeating a call). A provider that keeps the turn's tool calls in its
     * history may then collapse runs of identical calls in it, so that the next turn does not imitate them.
     *
     * @param endedWithoutAnswer {@code true} when the turn was cancelled or failed, reached its step limit, or was
     *                           stopped for a repeated call
     */
    default void collapseTurn(String question, String answer, boolean endedWithoutAnswer) {
        collapseTurn(question, answer);
    }

    // ---- Tools given as definitions (OpenAiCompatStandardToolCalling_261120_oo01) ----

    /**
     * Whether this provider gives the model the conversation's tools as definitions and reports the model's
     * calls as {@link ChatEvent#toolCall} events, instead of the conversation teaching a call format in the
     * prompt and reading calls from the reply's text. When it does, the conversation also hands it the
     * system message ({@link #setSystemMessage}), the results of the calls ({@link #addToolResults}), and the
     * calls of tools that do not drive the conversation ({@link #callTool}); and a {@link #sendPrompt} with a
     * blank prompt adds no user message, so the model answers the tool results just added.
     *
     * @return {@code true} for such a provider
     */
    default boolean callsToolsByDefinition() { return false; }

    /** @return the names of the tools the model is given now, for a provider that calls tools by definition; empty otherwise */
    default List<String> toolNames() { return List.of(); }

    /**
     * Makes {@code text} the conversation's system message, the first message of every request: the
     * harness's notes, the skill catalog and the project's instructions.
     *
     * @param text the system message
     */
    default void setSystemMessage(String text) { }

    /**
     * The external MCP servers this conversation is registered with ({@code ExternalMcpServersOfAConversation_261120_oo01}).
     * A provider that gives the model its tools as definitions lists their tools as {@code <server>__<tool>} from the
     * next {@link #setSystemMessage} on, and runs such a call through {@link #callTool} on that server. Others ignore it.
     *
     * @param servers each server's name and the URL of its MCP endpoint
     */
    default void setMcpServers(java.util.Map<String, String> servers) { }

    /**
     * Adds the results of the last reply's tool calls to the history, one per call, under each call's id.
     *
     * @param results the results, in the order of the calls
     */
    default void addToolResults(List<ToolCallResult> results) { }

    /**
     * Runs one tool that does not drive the conversation, through the MCP server that offers it.
     *
     * @param name          the tool's name
     * @param argumentsJson the arguments as a JSON object text
     * @return the observation, a text starting with {@code error: } when it failed, or {@code null} when this
     *         provider runs no tools
     */
    default String callTool(String name, String argumentsJson) { return null; }

    /**
     * As {@link #callTool(String, String)}, ended by {@code scope} when the turn is cancelled: a provider whose call
     * blocks on a connection registers what closes it, so the call returns at once with an error result.
     */
    default String callTool(String name, String argumentsJson, CancelScope scope) { return callTool(name, argumentsJson); }

    // ---- Calls a harness CLI makes over MCP, parked into the conversation's agent loop ----

    /**
     * Whether the model's calls reach this provider from a harness CLI over chat-ui's MCP server and are parked:
     * the CLI waits for each call's MCP response while the conversation's agent loop runs the call as one of its
     * own steps (tasks/todo.md, "Shrinking the composed prompt"). Such a provider also gives its tools as
     * definitions ({@link #callsToolsByDefinition}). The conversation runs every parked call itself, those that
     * do not drive it included, and never through {@link #callTool}.
     *
     * @return {@code true} for such a provider
     */
    default boolean parksToolCalls() { return false; }

    /**
     * Whether the conversation runs this provider's tool loop and so gives it a budget: a limit on the steps of a turn
     * and on its time, a warning before the limit, and one last request that must be answered in text at the limit.
     * A provider whose CLI runs the tool loop itself has none.
     */
    default boolean takesStepBudget() { return false; }

    /**
     * Parks one call the CLI made over MCP. Called on the thread that took the MCP request, not on the provider's
     * own actor thread, which is busy in {@link #sendPrompt}: the provider must take it safely from any thread.
     * The running {@link #sendPrompt} reports the call as a {@link ChatEvent#toolCall} event and returns; {@code answered}
     * is run once, by {@link #addToolResults}, or by {@link #endTurn} when the turn ends first.
     *
     * @param name          the tool's name
     * @param argumentsJson the arguments as a JSON object text
     * @param answered      what the party that waits does with the observation the CLI receives as the call's result:
     *                      it tells that party's actor, and does not block
     */
    default void parkToolCall(String name, String argumentsJson, java.util.function.Consumer<String> answered) {
        answered.accept("error: this conversation takes no MCP calls");
    }

    /**
     * The conversation's turn has ended: answered, asked the person, reached its step limit, was paused for an
     * urgent request, or failed. A provider whose CLI turn may still be running (parked on a call, or not yet at
     * its result) answers the calls still parked with a text that says the turn has ended, and stops the CLI's
     * turn, keeping its session for the next prompt.
     */
    default void endTurn() { }

    /**
     * The result of one tool call, for {@link #addToolResults}.
     *
     * @param callId   the id of the call it answers
     * @param toolName the tool's name
     * @param content  the observation the model is shown
     */
    record ToolCallResult(String callId, String toolName, String content) {}

    /**
     * Reads what this conversation did from the record the provider itself keeps on disk, newest
     * first up to {@code limit}, for {@code get_chat_log} after a restart
     * ({@code GetChatLogReadsPersistedHistory_261119_oo01}).
     *
     * <p>Called from the reader's own thread, not through this provider's actor: the reader is
     * usually waiting on a conversation that is in the middle of a turn. An implementation reads
     * only fields fixed at construction and files, and reads at most a bounded amount.</p>
     *
     * @param limit  how many entries at most
     * @param before epoch milliseconds; only entries recorded earlier are returned
     * @return the entries, oldest first, or {@code null} when this provider keeps no record of its
     *         own and the conversation's I/O log is to be read instead (the default)
     */
    default PersistedLog persistedLog(int limit, long before) { return null; }

    /** True if this provider supports interactive user prompts (tool permission dialogs, etc.). */
    default boolean supportsInteractivePrompts() { return false; }

    /** Sends a response to an interactive prompt (tool permission, yes/no, free text). */
    default void respond(String promptId, String response) throws IOException {
        throw new UnsupportedOperationException("Interactive prompts not supported by " + id());
    }

    /**
     * Returns whether the given prompt id is an outstanding plan-approval prompt
     * (emitted when Claude calls {@code ExitPlanMode}).
     *
     * <p>Plan approval is not a tool-permission reply: by the time the prompt is shown
     * the turn has already ended, so the answer must start a fresh turn rather than be
     * written back to the subprocess as a tool result. Callers use this to route the
     * response accordingly.</p>
     *
     * @param promptId the prompt identifier being answered
     * @return {@code true} if this id is an outstanding plan-approval prompt
     */
    default boolean isPlanApproval(String promptId) { return false; }

    /** Removes the given plan-approval prompt id from the outstanding set, if present. */
    default void clearPlanApproval(String promptId) { }

    /**
     * For providers whose interactive answers must resume via a fresh turn (rather than a
     * mid-turn write to a still-running request), returns the prompt text to enqueue as that
     * continuation turn, or {@code null} to fall back to {@link #respond}.
     *
     * <p>The tmux-driven Claude provider returns the key(s) to type at the on-screen dialog
     * (for example {@code "1"}); enqueuing that as a turn types it into the live TUI and the
     * continuation streams over SSE like a normal message. The default returns {@code null}
     * so other providers keep their existing in-turn {@link #respond} behaviour.
     *
     * @param promptId the prompt being answered
     * @param response the user's answer
     * @return the continuation prompt to enqueue, or {@code null} to use {@link #respond}
     */
    default String resolveApprovalToContinuation(String promptId, String response) { return null; }

    // ---- Autonomous events (output produced outside a sendPrompt turn) ----

    /**
     * Returns whether this provider can produce autonomous events — output that arrives while no
     * {@link #sendPrompt} turn is active, for example when a background job the model started
     * finishes, or a scheduled wake-up fires. Only such providers are polled by the idle monitor.
     *
     * @return {@code true} if autonomous events are possible for this provider
     */
    default boolean supportsAutonomousEvents() { return false; }

    /**
     * Returns whether autonomous output is currently buffered and waiting to be surfaced.
     *
     * <p>Non-blocking and cheap. The idle monitor calls this on the actor thread before
     * committing to a (blocking) drain, so it never reserves the session when nothing is pending.</p>
     *
     * @return {@code true} if at least one autonomous event is waiting
     */
    default boolean hasAutonomousActivity() { return false; }

    /**
     * Drains one autonomous turn, dispatching its events to {@code emitter} using the same shapes
     * as {@link #sendPrompt} (delta / thinking / result …), and returns whether any event was
     * surfaced.
     *
     * <p>This method blocks until the autonomous turn's {@code result} arrives (or the buffer
     * drains). It is called with {@code tellNow}, on a virtual thread of its own.</p>
     *
     * @param emitter callback that receives the streamed {@link ChatEvent} instances
     * @return {@code true} if at least one event was surfaced (an autonomous turn happened)
     */
    default boolean drainAutonomousActivity(Consumer<ChatEvent> emitter) { return false; }

    /**
     * Drains one autonomous turn as {@link #drainAutonomousActivity} does, and tells {@code done} whether any event was
     * surfaced instead of returning it. A provider whose autonomous turn ends later than this call returns overrides it
     * and tells {@code done} when the turn ends, from whatever thread that happens on. The default runs
     * {@link #drainAutonomousActivity}, so it must be called with {@code tellNow}, as that is.
     *
     * <p>{@code done} is told once.</p>
     *
     * @param emitter callback that receives the streamed {@link ChatEvent} instances
     * @param done    told whether at least one event was surfaced
     */
    default void drainAutonomousActivityThen(Consumer<ChatEvent> emitter, Consumer<Boolean> done) {
        done.accept(drainAutonomousActivity(emitter));
    }

    /** True if the given input is a slash command handled by this provider. */
    default boolean isCommand(String input) { return false; }

    /**
     * Whether carrying out this command is an exchange with the backing process or model, as
     * opposed to a change of this program's own settings. Such an exchange is written to the I/O
     * log, which records what the backing process was asked and what it answered.
     */
    default boolean isExchangeWithBackend(String input) { return false; }

    /** Handles a slash command and returns response events. */
    default List<ChatEvent> handleCommand(String input) {
        return List.of(ChatEvent.error("Slash commands not supported by provider: " + id()));
    }

    /**
     * Handles a slash command as {@link #handleCommand} does, and tells {@code answered} the response events instead of
     * returning them. A provider whose command is answered later than this call returns (a command a CLI carries out)
     * overrides it and tells {@code answered} then, from whatever thread that happens on.
     *
     * <p>{@code answered} is told once.</p>
     */
    default void handleCommandThen(String input, Consumer<List<ChatEvent>> answered) {
        answered.accept(handleCommand(input));
    }

    /** Provider capabilities for conditional feature activation. */
    default ProviderCapabilities capabilities() { return ProviderCapabilities.DEFAULT; }

    /**
     * Detects an API key from environment variables specific to this provider.
     * Returns null if no relevant env var is set.
     * Override in each provider (e.g., ANTHROPIC_API_KEY, OPENAI_API_KEY).
     */
    default String detectEnvApiKey() { return null; }

    /**
     * A model entry returned by {@link #getAvailableModels()}.
     *
     * @param name   the value the conversation's model is set to
     * @param label  what the model list shows, or {@code null} to show the name; Claude Code's entries say their window
     */
    record ModelEntry(String name, String type, String server, String label) {
        /** An entry shown by its name. */
        public ModelEntry(String name, String type, String server) { this(name, type, server, null); }
    }
}
