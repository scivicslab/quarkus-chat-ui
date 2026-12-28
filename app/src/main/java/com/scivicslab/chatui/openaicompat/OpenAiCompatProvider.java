package com.scivicslab.chatui.openaicompat;

import com.scivicslab.chatui.core.provider.CancelScope;
import com.scivicslab.chatui.kernel.StateOwner;
import com.scivicslab.chatui.agent.ContextBudget;
import com.scivicslab.chatui.agent.ConversationToolCatalog;
import com.scivicslab.chatui.agent.ToolCatalog;
import com.scivicslab.chatui.openaicompat.client.ChatMessage;
import com.scivicslab.chatui.openaicompat.client.ContextLengthExceededException;
import com.scivicslab.chatui.openaicompat.client.OpenAiCompatClient;
import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.core.provider.OneOffCall;
import com.scivicslab.chatui.core.provider.OneOffRequest;
import com.scivicslab.chatui.core.provider.ProviderCapabilities;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.chatui.core.rest.TokenUsage;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * LlmProvider implementation for OpenAI-compatible HTTP APIs (vLLM, Ollama, NemoClaw, etc.).
 *
 * <p>Maintains per-request conversation history for context, with automatic trimming
 * on context-length overflow.</p>
 *
 * <p>The model is given the conversation's tools as OpenAI tool definitions, and its calls come back from the
 * server's {@code tool_calls} ({@code OpenAiCompatStandardToolCalling_261120_oo01}). The tools that do not drive
 * the conversation are listed and run through an MCP client to chat-ui's MCP server; the ones that do come from
 * {@link ConversationToolCatalog} and are run by the conversation itself.</p>
 */
public class OpenAiCompatProvider implements LlmProvider {

    private static final Logger logger = Logger.getLogger(OpenAiCompatProvider.class.getName());
    private static final int MAX_TRIM_RETRIES = 5;

    private final List<OpenAiCompatClient> clients;
    // volatile because GET .../status reads it from the request thread while this provider's own
    // thread writes it (ModelBelongsToTheConversation_260906_oo01) — the same reason
    // ChatSession.busy is volatile (BusyStateReadableSnapshot_260828_oo01).
    /**
     * What other threads read of this provider's settings (the REST views read the model and the temperature while a turn
     * runs): a copy the provider tells its one owner, an actor, at each change.
     */
    private static final class Shown {
        String model;
        Double temperature;
        /** The history as the provider last told it, for a read that must not wait for a running turn. */
        List<ChatMessage> history = List.of();
    }

    private final StateOwner<Shown> shown = new StateOwner<>("openai-compat-settings", new Shown());

    /** The model the next request uses: the owner's, so a setter on any thread is seen by the request that follows. */
    private String currentModel() {
        return shown.ask(s -> s.model);
    }

    /** Tells the owner a copy of the history; the turn calls this after each change of it. */
    private void publishHistory() {
        List<ChatMessage> copy = List.copyOf(history);
        shown.tell(s -> s.history = copy);
    }

    private void putCurrentModel(String value) {
        shown.run(s -> s.model = value);
    }
    /** The client of chat-ui's MCP server for this conversation, or {@code null} when it has none (a test). */
    private final McpToolClient mcp;
    /** The tools the model is given, read again whenever the system message is set at a turn's start. */
    private List<ToolDefinition> tools = List.of();
    /** The conversation's external MCP servers, by name ({@code ExternalMcpServersOfAConversation_261120_oo01}). */
    private java.util.Map<String, McpToolClient> externalServers = java.util.Map.of();
    /** Separates an external server's name from its tool's name in the name the model is given. */
    public static final String EXTERNAL_SEPARATOR = "__";
    /** What OpenAI accepts as a function name. */
    private static final java.util.regex.Pattern FUNCTION_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,64}");

    // Conversation history for context (not managed by actor — provider owns it)
    private final LinkedList<ChatMessage> history = new LinkedList<>();
    /**
     * Context length assumed when the server does not report {@code max_model_len} for the model in
     * use. 128K tokens is the agreed floor for the models this system talks to
     * ({@code TurnResourceLimits_260830_oo01}).
     */
    private static final int DEFAULT_CONTEXT_TOKENS = 128_000;
    /**
     * Share of the model's context length the conversation history may occupy. The rest is left for
     * the reply and for the estimate being wrong: the estimate is char-based, not a real tokenizer.
     */
    private static final double HISTORY_SHARE = 0.5;
    /**
     * Share of the history budget the history is cut down to once it exceeds the budget. The room this frees
     * lets the following steps add their messages without dropping any, so the request keeps the same head
     * and the server can reuse what it read for the step before ({@code TrimHistoryInOneCut_261212_oo01}).
     */
    private static final double HISTORY_TRIM_TARGET_SHARE = 0.75;
    /**
     * Fewest tokens a reply is ever allowed to run to, however full the window already is. Below this a
     * request would be refused or cut in a few sentences; the server's own context check, and the
     * history trimming that follows it, decide what happens when even this does not fit.
     */
    static final int MIN_REPLY_TOKENS = 2_048;
    /** The least tokens kept free of the window for the prompt estimate being wrong. */
    private static final int REPLY_MARGIN_MIN_TOKENS = 1_024;
    /**
     * Most tokens a reply is allowed to run to, unless {@code chat-ui.max-reply-tokens} says otherwise. A reply
     * budget of the whole room left in a 262,144-token window (224,982 on one request) leaves nothing for the
     * prompt estimate being wrong: a request whose real prompt was 4,700 tokens over the estimate was refused,
     * and every retry was refused again.
     */
    public static final int DEFAULT_MAX_REPLY_TOKENS = 65_536;
    /** Most tokens a reply is allowed to run to; {@link #DEFAULT_MAX_REPLY_TOKENS} unless set. */
    private int maxReplyTokens = DEFAULT_MAX_REPLY_TOKENS;
    /** The share of the window kept free for the same reason, when that is more than the minimum. */
    private static final double REPLY_MARGIN_SHARE = 0.02;
    /** How many leading messages are collapsed turns rather than the running turn's steps
     *  ({@code TurnResourceLimits_260830_oo01}). */
    private int collapsedCount = 0;

    /**
     * Creates a provider that connects to one or more OpenAI-compatible servers, with no MCP server: the model is
     * given only the tools that drive the conversation.
     *
     * @param serverUrls   base URLs of the LLM servers (e.g. {@code http://localhost:8000})
     * @param defaultModel the model name to use when none is explicitly requested
     */
    public OpenAiCompatProvider(List<String> serverUrls, String defaultModel) {
        this(serverUrls, defaultModel, null);
    }

    /**
     * Creates a provider whose tools come from an MCP server.
     *
     * @param serverUrls   base URLs of the LLM servers
     * @param defaultModel the model name to use when none is explicitly requested
     * @param mcp          the client of chat-ui's MCP server for this conversation, or {@code null} for none
     */
    public OpenAiCompatProvider(List<String> serverUrls, String defaultModel, McpToolClient mcp) {
        this.clients = serverUrls.stream()
                .map(OpenAiCompatClient::new)
                .toList();
        putCurrentModel(defaultModel);
        this.mcp = mcp;
        this.tools = drivingTools();
    }

    /** {@inheritDoc} */
    @Override public String id() { return "openai-compat"; }

    /** {@inheritDoc} */
    @Override public String displayName() { return "OpenAI-compatible LLM"; }

    /** {@inheritDoc} */
    @Override public ProviderCapabilities capabilities() { return ProviderCapabilities.OPENAI_COMPAT; }

    /** {@inheritDoc} */
    @Override public String getCurrentModel() { return shown.ask(s -> s.model); }

    /** {@inheritDoc} */
    @Override public boolean callsToolsByDefinition() { return true; }

    /** {@inheritDoc} */
    @Override public List<String> toolNames() { return tools.stream().map(ToolDefinition::name).toList(); }

    /**
     * {@inheritDoc}
     *
     * <p>Called at the start of each turn, so the tool list is read again here: a conversation's tool set,
     * and the plugin tools, may have changed since the last turn.</p>
     */
    @Override
    public void setSystemMessage(String text) {
        if (!history.isEmpty() && history.getFirst() instanceof ChatMessage.System) {
            history.set(0, new ChatMessage.System(text));
            publishHistory();
        } else {
            history.addFirst(new ChatMessage.System(text));
            publishHistory();
            collapsedCount++;
        }
        tools = readTools();
    }

    @Override
    public void setMcpServers(java.util.Map<String, String> servers) {
        java.util.Map<String, McpToolClient> clientsByName = new java.util.LinkedHashMap<>();
        servers.forEach((name, url) -> clientsByName.put(name, new McpToolClient(url, null)));
        externalServers = java.util.Collections.unmodifiableMap(clientsByName);
    }

    /** @return the tools the model is given now */
    List<ToolDefinition> tools() {
        return tools;
    }

    /** @return the MCP server's tools, then the tools that drive the conversation */
    private List<ToolDefinition> readTools() {
        List<ToolDefinition> all = new ArrayList<>();
        if (mcp != null) {
            try {
                all.addAll(mcp.listTools());
            } catch (McpToolClient.McpException e) {
                logger.warning("tools/list to " + mcp.endpoint() + " failed; the model is given only the tools"
                        + " that drive the conversation: " + e.getMessage());
            }
        }
        externalServers.forEach((server, client) -> {
            try {
                for (ToolDefinition t : client.listTools()) {
                    String name = server + EXTERNAL_SEPARATOR + t.name();
                    if (!FUNCTION_NAME.matcher(name).matches()) {
                        logger.warning("Tool '" + t.name() + "' of MCP server " + server + " is not given to the model:"
                                + " '" + name + "' is not a valid function name");
                        continue;
                    }
                    all.add(new ToolDefinition(name, t.description(), t.parametersJson()));
                }
            } catch (McpToolClient.McpException e) {
                logger.warning("tools/list to MCP server " + server + " (" + client.endpoint() + ") failed; its tools"
                        + " are not given to the model this turn: " + e.getMessage());
            }
        });
        all.addAll(drivingTools());
        return List.copyOf(all);
    }

    /** @return the definitions of the tools the conversation runs itself, from {@link ConversationToolCatalog} */
    static List<ToolDefinition> drivingTools() {
        return ConversationToolCatalog.builtInTools().values().stream().filter(ToolCatalog.Spec::drivesConversation)
                .map(spec -> new ToolDefinition(spec.name(), spec.description(), spec.inputSchema().toString()))
                .toList();
    }

    /** The conversation runs this provider's tool loop, so it gives it a step and time budget. */
    @Override
    public boolean takesStepBudget() { return true; }

    @Override
    public void addToolResults(List<ToolCallResult> results) {
        for (ToolCallResult r : results) {
            history.addLast(new ChatMessage.ToolResult(r.callId(), r.toolName(), r.content()));
            publishHistory();
        }
    }

    /** {@inheritDoc} Runs it through chat-ui's MCP server, which records it to the I/O log. */
    @Override
    public String callTool(String name, String argumentsJson) {
        return callTool(name, argumentsJson, CancelScope.NEVER);
    }

    /** {@inheritDoc} The call's HTTP request is ended by {@code scope} when the turn is cancelled. */
    @Override
    public String callTool(String name, String argumentsJson, CancelScope scope) {
        McpToolClient client = mcp;
        String tool = name;
        int at = name.indexOf(EXTERNAL_SEPARATOR);
        if (at > 0 && externalServers.containsKey(name.substring(0, at))) {
            client = externalServers.get(name.substring(0, at));
            tool = name.substring(at + EXTERNAL_SEPARATOR.length());
        }
        if (client == null) return "error: tool '" + name + "' cannot be run: this conversation has no MCP server";
        McpToolClient.Result r = client.callTool(tool, argumentsJson, scope);
        return r.isError() && !r.text().startsWith("error: ") ? "error: " + r.text() : r.text();
    }

    /**
     * Sets the model to use for subsequent requests.
     *
     * @param model the model identifier
     */
    @Override public void setModel(String model) { putCurrentModel(model); }

    /**
     * Returns {@code null} because OpenAI-compatible providers do not use persistent sessions.
     *
     * @return always {@code null}
     */
    @Override public String getSessionId() { return null; }

    /**
     * Detects an API key from the {@code LLM_API_KEY} environment variable.
     * Most local deployments do not require a key.
     *
     * @return the API key value, or {@code null} if the variable is not set
     */
    @Override
    public String detectEnvApiKey() {
        // Most local deployments don't need a key, but check a common var
        return System.getenv("LLM_API_KEY");
    }

    /**
     * Queries all configured servers and returns the union of their available models.
     *
     * @return list of model entries, each annotated with its server host
     */
    @Override
    public List<ModelEntry> getAvailableModels() {
        List<ModelEntry> models = new ArrayList<>();
        for (OpenAiCompatClient client : clients) {
            String server = extractHost(client.getBaseUrl());
            for (String name : client.fetchModels()) {
                models.add(new ModelEntry(name, "openai-compat", server));
            }
        }
        // Auto-select the first available model if currentModel is still a placeholder
        if (!models.isEmpty() && (currentModel() == null || currentModel().isBlank() || currentModel().equals("default"))) {
            putCurrentModel(models.get(0).name());
            logger.info("Auto-selected model: " + currentModel());
        }
        return models;
    }

    /**
     * Sends a prompt to the selected model via the OpenAI-compatible chat completions API,
     * streaming results back through the emitter. Automatically trims conversation history
     * when the context length is exceeded.
     *
     * @param prompt  the user's prompt text
     * @param model   the model to use, or {@code null} to keep the current model
     * @param emitter callback that receives streamed {@link ChatEvent}s
     * @param ctx     provider context containing images and other request metadata
     */
    /** What this conversation asks the server to sample at; {@code null} asks for nothing. */

    /**
     * {@inheritDoc}
     *
     * <p>Set on every client this provider holds: which one serves a turn depends on the model,
     * and the conversation's temperature does not.</p>
     */
    /** @param tokens most tokens a reply may run to; ignored unless positive */
    public void setMaxReplyTokens(int tokens) {
        if (tokens > 0) maxReplyTokens = tokens;
    }

    @Override
    public void setTemperature(Double temperature) {
        shown.run(s -> s.temperature = temperature);
        for (OpenAiCompatClient c : clients) {
            c.setTemperature(temperature);
        }
    }

    @Override
    public Double getTemperature() {
        return shown.ask(s -> s.temperature);
    }

    @Override
    public void sendPrompt(String prompt, String model, Consumer<ChatEvent> emitter, ProviderContext ctx) {
        if (model != null && !model.isBlank()) putCurrentModel(model);

        // If model is still a placeholder, try to resolve it from the server
        if (currentModel() == null || currentModel().isBlank() || currentModel().equals("default")) {
            getAvailableModels();
        }
        if (currentModel() == null || currentModel().isBlank() || currentModel().equals("default")) {
            emitter.accept(ChatEvent.error("No model available. Please check that your LLM server is running and reachable."));
            return;
        }

        List<String> imageDataUrls = ctx.imageDataUrls() != null ? ctx.imageDataUrls() : List.of();
        // A blank prompt follows the tool results just added: the model answers them, and no user
        // message is added (OpenAiCompatStandardToolCalling_261120_oo01).
        boolean addsUserMessage = prompt != null && !prompt.isBlank() || !imageDataUrls.isEmpty();
        if (addsUserMessage) { history.addLast(new ChatMessage.User(prompt == null ? "" : prompt, imageDataUrls)); publishHistory(); }
        // A request that goes on from the start of its reply replaces the reply it asks for again: the one before
        // is dropped, and the start is sent as the last assistant message (not kept in the history until it is answered).
        String prefill = ctx.prefill() == null || ctx.prefill().isEmpty() ? null : ctx.prefill();
        if (prefill != null && !history.isEmpty() && history.peekLast() instanceof ChatMessage.Assistant) {
            history.pollLast();
            publishHistory();
        }
        fitHistoryToBudget();

        String requestModel = currentModel();   // one model for the whole request, whatever a setter does meanwhile
        OpenAiCompatClient client = selectClient(requestModel);
        if (client == null) {
            emitter.accept(ChatEvent.error("No server available for model: " + requestModel));
            if (addsUserMessage) { history.pollLast(); publishHistory(); }
            return;
        }

        int retries = 0;
        // What a refused request taught about this one: how far the estimate fell short of the server's own
        // count, and the window the server said it has. Both stay for the retries of this prompt.
        double correction = 1.0;
        int serverWindow = -1;
        while (retries <= MAX_TRIM_RETRIES) {
            if (ctx.cancel().isCancelled()) return;
            List<ChatMessage> snapshot = List.copyOf(history);
            final int currentRetry = retries;
            int estimated = estimateRequestTokens(requestModel, snapshot, tools);
            int window = serverWindow > 0 ? serverWindow : client.getMaxModelLen(requestModel);
            int maxTokens = replyBudgetTokens(window, (int) Math.ceil(estimated * correction), maxReplyTokens);
            try {
                StringBuilder assistantBuf = new StringBuilder();
                List<ChatMessage.ToolCallRequest.ToolCall> calls = new ArrayList<>();
                TokenUsage[] usage = {null};
                client.sendPrompt(requestModel, snapshot, ctx.noThink(), maxTokens,
                    tools, new OpenAiCompatClient.StreamCallback() {
                        @Override public void onDelta(String content) {
                            assistantBuf.append(content);
                            emitter.accept(ChatEvent.delta(content));
                        }
                        @Override public void onReasoning(String reasoning) {
                            // Reasoning is shown but never kept: it is not part of the answer, so
                            // it stays out of assistantBuf and therefore out of the history entry
                            // added in onComplete and out of the text parsed for tool calls.
                            emitter.accept(ChatEvent.thinking(reasoning));
                        }
                        @Override public void onToolCalls(List<ChatMessage.ToolCallRequest.ToolCall> toolCalls) {
                            calls.addAll(toolCalls);
                        }
                        @Override public void onUsage(TokenUsage reported) {
                            usage[0] = reported;
                        }
                        @Override public void onComplete(long durationMs, String finishReason) {
                            String response = assistantBuf.toString();
                            if (wasCutOff(finishReason) && ctx.handlesCutOff()) {
                                // The caller continues the turn itself: keep what was written, so the
                                // next request carries it, and say the text is unfinished instead of
                                // failing. Reasoning stays out of the history, as it does for a reply
                                // that finished (RunawayGenerationLimits_260915_oo01).
                                logger.warning("Reply cut off at the token limit after "
                                        + response.length() + " chars; partial reply kept");
                                history.addLast(new ChatMessage.Assistant(response));
                                publishHistory();
                                fitHistoryToBudget();
                                emitter.accept(ChatEvent.cutOff(String.valueOf(response.length())));
                                return;
                            }
                            if (wasCutOff(finishReason)) {
                                // Not an answer: the server stopped mid-sentence at a token limit.
                                // Kept out of the history as well as reported, because a truncated
                                // assistant message is what the next turn would be built on
                                // (RunawayGenerationLimits_260915_oo01).
                                logger.warning("Reply cut off at the token limit after "
                                        + response.length() + " chars");
                                emitter.accept(ChatEvent.error(
                                        "The reply was cut off at the token limit (finish_reason=length)."));
                                return;
                            }
                            if (calls.isEmpty()) {
                                history.addLast(new ChatMessage.Assistant(prefill == null ? response : prefill + response));
                                publishHistory();
                            } else {
                                // The calls and the text written with them are one message; each call's
                                // result follows it under the call's id (addToolResults).
                                history.addLast(new ChatMessage.ToolCallRequest(response, List.copyOf(calls)));
                                publishHistory();
                                for (ChatMessage.ToolCallRequest.ToolCall c : calls) {
                                    emitter.accept(ChatEvent.toolCall(c.id(), c.name(), c.arguments()));
                                }
                            }
                            fitHistoryToBudget();
                            if (currentRetry > 0) {
                                logger.info("Context overflow recovered after " + currentRetry
                                        + " trim(s). Session preserved with "
                                        + history.size() + " messages.");
                            }
                            emitter.accept(ChatEvent.result(null, 0.0, durationMs, requestModel, false, usage[0]));
                        }
                        @Override public void onError(String message) {
                            emitter.accept(ChatEvent.error(message));
                        }
                    }, ctx.onRequestBody(), ctx.noToolCalls(), ctx.cancel(), prefill);
                return;
            } catch (ContextLengthExceededException e) {
                retries++;
                // The server's own count says by how much the estimate fell short. The reply budget is
                // shrunk first, from that count; the history is trimmed only when the prompt alone leaves
                // no more than the smallest reply. Trimming while the estimate stays wrong lowered the
                // estimate and raised the reply budget by as much, so the request stayed as large.
                ContextOverflow overflow = ContextOverflow.parse(e.getMessage());
                if (overflow.window() > 0) serverWindow = overflow.window();
                if (overflow.promptTokens() > 0 && estimated > 0) {
                    correction = Math.max(correction, overflow.promptTokens() * 1.02 / estimated);
                } else {
                    correction *= 1.25;
                }
                int windowNow = serverWindow > 0 ? serverWindow : window;
                int knownPrompt = overflow.promptTokens() > 0
                        ? overflow.promptTokens() : (int) Math.ceil(estimated * correction);
                boolean promptLeavesNoRoom = windowNow > 0
                        && knownPrompt + MIN_REPLY_TOKENS + replyMarginTokens(windowNow) > windowNow;
                boolean replyAtFloor = maxTokens <= MIN_REPLY_TOKENS;
                if (promptLeavesNoRoom || replyAtFloor) {
                    if (retries > MAX_TRIM_RETRIES || history.size() <= 2) {
                        emitter.accept(ChatEvent.error("Context too long even after trimming."));
                        return;
                    }
                    logger.warning("Context length exceeded, trimming history (attempt " + retries + "): "
                            + e.getMessage());
                    emitter.accept(ChatEvent.thinking("Context too long, trimming history..."));
                    trimHistory();
                } else {
                    if (retries > MAX_TRIM_RETRIES) {
                        emitter.accept(ChatEvent.error("Context too long even after trimming."));
                        return;
                    }
                    logger.warning("Context length exceeded, shrinking the reply budget from " + maxTokens
                            + " (attempt " + retries + "): " + e.getMessage());
                    emitter.accept(ChatEvent.thinking("Context too long, shrinking the reply budget..."));
                }
            }
        }
    }

    /**
     * Empties the context the next prompt is built from
     * ({@code ForgetTheConversationOnBothSides_260917_oo01}).
     */
    @Override
    public void clearHistory() {
        history.clear();
        publishHistory();
        collapsedCount = 0;
    }

    @Override
    public String requestMessagesJson() {
        return RequestMessagesJson.toJson(shown.ask(s -> s.history));
    }

    /**
     * Replaces the history with the given array whole. A history over the budget is refused, not
     * trimmed: trimming would make the array that is sent differ from the one that was given.
     * The replaced array is treated as already collapsed, so a later {@link #collapseTurn} only
     * replaces what the next turn adds.
     */
    @Override
    public String replaceRequestMessages(String json) {
        List<ChatMessage> messages;
        try {
            messages = RequestMessagesJson.parse(json);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        int used = 0;
        for (ChatMessage m : messages) used += ContextBudget.estimateMessageTokens(contentOf(m));
        int budget = historyBudgetTokens();
        if (used > budget) {
            return "too long: about " + used + " tokens, the budget for this model is " + budget;
        }
        history.clear();
        publishHistory();
        history.addAll(messages);
        publishHistory();
        collapsedCount = history.size();
        return null;
    }

    /**
     * Ends a turn in the history ({@code OpenAiCompatStandardToolCalling_261120_oo01}). Of what the turn added,
     * the question, the replies that called tools with the results of those calls, and the answer are kept;
     * the notes the conversation sent between steps, and the replies that were neither, are dropped. A call
     * with no result, such as the {@code ask_person} that ended the turn, is dropped too: a request whose call
     * has no answer is refused by the server.
     *
     * @param question the turn's question, as the person or the requesting conversation wrote it
     * @param answer   the turn's answer, or {@code null} when it has none
     */
    @Override
    public void collapseTurn(String question, String answer) {
        collapseTurn(question, answer, false);
    }

    /**
     * As {@link #collapseTurn(String, String)}. A turn that ended without a plain-text answer also has each run of
     * identical consecutive calls collapsed to its first call and one note ({@link #collapseRepeatedCalls}): the next
     * turn's model imitates a long run it can read in the history, and starts the same loop again.
     */
    @Override
    public void collapseTurn(String question, String answer, boolean endedWithoutAnswer) {
        if (question == null || question.isBlank()) return;
        List<ChatMessage> turn = new ArrayList<>(history.subList(Math.min(collapsedCount, history.size()), history.size()));
        while (history.size() > collapsedCount) history.removeLast();
        publishHistory();
        history.addLast(new ChatMessage.User(question, List.of()));
        publishHistory();
        java.util.Set<String> answered = new java.util.HashSet<>();
        for (ChatMessage m : turn) if (m instanceof ChatMessage.ToolResult r) answered.add(r.toolCallId());
        java.util.Set<String> kept = new java.util.HashSet<>();
        List<ChatMessage> turnPart = new ArrayList<>();
        for (ChatMessage m : turn) {
            if (m instanceof ChatMessage.ToolCallRequest t) {
                List<ChatMessage.ToolCallRequest.ToolCall> withResults =
                        t.toolCalls().stream().filter(c -> answered.contains(c.id())).toList();
                if (withResults.isEmpty()) continue;
                turnPart.add(new ChatMessage.ToolCallRequest(t.content(), withResults));
                withResults.forEach(c -> kept.add(c.id()));
            } else if (m instanceof ChatMessage.ToolResult r && kept.contains(r.toolCallId())) {
                turnPart.add(r);
            }
        }
        history.addAll(endedWithoutAnswer ? collapseRepeatedCalls(turnPart) : turnPart);
        publishHistory();
        if (answer != null && !answer.isBlank()) {
            history.addLast(new ChatMessage.Assistant(answer));
            publishHistory();
        }
        collapsedCount = history.size();
        fitHistoryToBudget();
    }

    /**
     * Collapses each run of identical consecutive tool calls in a turn's messages to its first call, its result, and
     * one assistant note saying how many more were removed. Two calls are identical when they name the same tool, take
     * the same arguments (the same JSON, whatever the key order and spacing) and got the same result text. Text the
     * model wrote with a call ends a run, and a call that differs ends it too; everything else is kept as it is.
     *
     * <p>The messages must be a turn's kept messages: each reply that called tools followed by one result for each of
     * its calls. A call is dropped together with its result, so every call that stays has its result, and the note goes
     * after the results of the calls before it, never between a call and its result.</p>
     *
     * @param turn the turn's tool-call replies and results, in order
     * @return the turn's messages with the runs collapsed; {@code turn} itself when no run was found
     */
    static List<ChatMessage> collapseRepeatedCalls(List<ChatMessage> turn) {
        java.util.Map<String, ChatMessage.ToolResult> resultOf = new java.util.HashMap<>();
        for (ChatMessage m : turn) if (m instanceof ChatMessage.ToolResult r) resultOf.put(r.toolCallId(), r);
        List<ChatMessage> out = new ArrayList<>();
        java.util.Set<String> keptIds = new java.util.HashSet<>();
        String runName = null;
        String runArguments = null;
        String runResult = null;
        int removed = 0;
        for (ChatMessage m : turn) {
            if (m instanceof ChatMessage.ToolCallRequest t) {
                boolean hasText = t.content() != null && !t.content().isBlank();
                if (hasText) {
                    if (removed > 0) out.add(repeatNote(removed));
                    removed = 0;
                    runName = null;
                }
                List<ChatMessage.ToolCallRequest.ToolCall> keep = new ArrayList<>();
                for (ChatMessage.ToolCallRequest.ToolCall c : t.toolCalls()) {
                    ChatMessage.ToolResult r = resultOf.get(c.id());
                    String result = r == null ? "" : r.content();
                    if (!hasText && runName != null && runName.equals(c.name())
                            && com.scivicslab.chatui.agent.RepeatedCallDetector.sameArguments(runArguments, c.arguments())
                            && java.util.Objects.equals(runResult, result)) {
                        removed++;
                        continue;
                    }
                    if (removed > 0) {
                        out.add(repeatNote(removed));
                        removed = 0;
                    }
                    runName = c.name();
                    runArguments = c.arguments();
                    runResult = result;
                    keep.add(c);
                }
                if (!keep.isEmpty()) {
                    out.add(keep.size() == t.toolCalls().size() ? t : new ChatMessage.ToolCallRequest(t.content(), keep));
                    keep.forEach(c -> keptIds.add(c.id()));
                }
            } else if (m instanceof ChatMessage.ToolResult r) {
                if (keptIds.contains(r.toolCallId())) out.add(r);
            } else {
                out.add(m);
            }
        }
        if (removed > 0) out.add(repeatNote(removed));
        return out;
    }

    private static ChatMessage repeatNote(int removed) {
        return new ChatMessage.Assistant("The same call was repeated " + removed
                + " more times with the same result and was removed from the history.");
    }

    /**
     * Drops the oldest message after the system message, keeping {@link #collapsedCount} pointing at the same
     * boundary. A reply that called tools goes together with the results of its calls, and a result whose call
     * is gone goes too: the server refuses a call without its result and a result without its call.
     *
     * @return the estimated tokens dropped
     */
    private int evictOldest() {
        int at = !history.isEmpty() && history.getFirst() instanceof ChatMessage.System ? 1 : 0;
        if (history.size() <= at) return 0;
        ChatMessage removed = history.remove(at);
        int tokens = ContextBudget.estimateMessageTokens(contentOf(removed));
        if (collapsedCount > at) collapsedCount--;
        while (history.size() > at && history.get(at) instanceof ChatMessage.ToolResult r) {
            history.remove(at);
            publishHistory();
            tokens += ContextBudget.estimateMessageTokens(contentOf(r));
            if (collapsedCount > at) collapsedCount--;
        }
        return tokens;
    }

    /**
     * When the history's estimated tokens exceed the budget the model's context length allows, drops the
     * oldest messages until they fit {@link #HISTORY_TRIM_TARGET_SHARE} of that budget; under the budget,
     * drops nothing.
     *
     * <p>This used to be a cap on the number of messages (20), which ignored how large a message
     * was: one message of ten characters and one of twenty thousand counted the same. It also had
     * nothing to do with the model — a 128K-token model was held to the same twenty messages as a
     * small one. During an agent-loop turn each step adds two messages, so the count alone decided
     * how far back a step could see, and a long turn silently lost its early observations while
     * most of the context window stayed empty
     * ({@code TurnResourceLimits_260830_oo01} "会話履歴の上限が件数なのはなぜ駄目か").</p>
     *
     * <p>Messages are dropped one at a time rather than in pairs, because during a turn the
     * history is not a strict user/assistant alternation: an agent-loop step contributes a prompt
     * and a reply, and a collapsed turn contributes a question and an answer. The last message is
     * never dropped — it is the prompt about to be sent.</p>
     */
    private void fitHistoryToBudget() {
        int budget = historyBudgetTokens();
        int used = estimateHistoryTokens();
        if (used <= budget) return;
        // Cut well below the budget in one go: dropping only what crosses the line would drop the oldest
        // message again on nearly every step, which changes the request's head each time, so the server
        // could reuse none of what it read for the previous step (TrimHistoryInOneCut_261212_oo01).
        int target = (int) (budget * HISTORY_TRIM_TARGET_SHARE);
        int keep = !history.isEmpty() && history.getFirst() instanceof ChatMessage.System ? 2 : 1;
        while (used > target && history.size() > keep) {
            int dropped = evictOldest();
            if (dropped == 0 && history.size() > keep) dropped = 1;
            used -= dropped;
        }
    }

    /** @return the server's own context length of the current model, or -1 when it has not reported one */
    @Override
    public int contextWindowTokens() {
        return contextWindowTokens(currentModel());
    }

    /** @return the server's own context length of {@code model}, or -1 when it has not reported one */
    @Override
    public int contextWindowTokens(String model) {
        if (model == null || model.isBlank()) return -1;
        OpenAiCompatClient client = selectClient(model);
        if (client == null) return -1;
        int window = client.getMaxModelLen(model);
        if (window <= 0) {
            // The server's list of models carries it; read the list once when nothing has asked for it yet.
            client.fetchModels();
            window = client.getMaxModelLen(model);
        }
        return window;
    }

    /** @return how many tokens the history may occupy, from the model's own reported context length */
    private int historyBudgetTokens() {
        int contextTokens = -1;
        // Guard the model name: selectClient asks each client whether it serves this model, and
        // servesModel does contains() on an immutable list, which rejects null before any model
        // list has been fetched. collapseTurn can reach here before a model has been resolved.
        if (currentModel() != null && !currentModel().isBlank()) {
            OpenAiCompatClient client = selectClient(currentModel());
            if (client != null) contextTokens = client.getMaxModelLen(currentModel());
        }
        if (contextTokens <= 0) contextTokens = DEFAULT_CONTEXT_TOKENS;
        return (int) (contextTokens * HISTORY_SHARE);
    }

    /**
     * The {@code max_tokens} to send, with {@link #DEFAULT_MAX_REPLY_TOKENS} as the most a reply may run to.
     *
     * @see #replyBudgetTokens(int, int, int)
     */
    static int replyBudgetTokens(int contextTokens, int promptTokens) {
        return replyBudgetTokens(contextTokens, promptTokens, DEFAULT_MAX_REPLY_TOKENS);
    }

    /**
     * The {@code max_tokens} to send: the room left in the model's window after the prompt, less a safety
     * margin, no more than {@code maxReply} and never below {@link #MIN_REPLY_TOKENS}. It is sent with every
     * request: without it each server applies its own default, which is far below the window on some (32,768
     * tokens on one broker deployment), and a long reply is cut off the moment it passes that default. When the
     * server reports no window, the {@link #DEFAULT_CONTEXT_TOKENS} the history budget assumes is taken.
     *
     * <p>The prompt size is an estimate from characters ({@link ContextBudget}), which falls short for
     * Japanese text (about 1.7 characters to a token, not 2); the cap keeps the total under the window when it
     * does, and a refused request corrects the estimate from the server's own count.</p>
     *
     * @param contextTokens the model's context length as the server reported it; at or below zero when it did not
     * @param promptTokens  the estimated tokens of the whole request
     * @param maxReply      the most tokens a reply may run to
     * @return the value to send
     */
    static int replyBudgetTokens(int contextTokens, int promptTokens, int maxReply) {
        int window = contextTokens > 0 ? contextTokens : DEFAULT_CONTEXT_TOKENS;
        int room = window - promptTokens - replyMarginTokens(window);
        int budget = Math.max(Math.min(room, maxReply), MIN_REPLY_TOKENS);
        return Math.min(budget, window);
    }

    /** @return the tokens kept free of the window for the prompt estimate being wrong */
    private static int replyMarginTokens(int window) {
        return Math.max(REPLY_MARGIN_MIN_TOKENS, (int) (window * REPLY_MARGIN_SHARE));
    }

    /**
     * The estimated tokens of a whole request before the reply: the request body as it is sent, so the system
     * message, every history message and the tool definitions are all in it.
     *
     * @return the estimate, from the body's characters
     */
    static int estimateRequestTokens(String model, List<ChatMessage> messages, List<ToolDefinition> tools) {
        return ContextBudget.estimateTokens(OpenAiCompatClient.requestBodyForEstimate(model, messages, tools));
    }

    /**
     * {@link #replyBudgetTokens} for one request, with the window read from the server's model list
     * ({@code max_model_len} in {@code /v1/models}, cached by the client).
     *
     * @return the value to send as {@code max_tokens}; {@code 0} only when there is no client or model
     */
    private int maxTokensFor(OpenAiCompatClient client, String model, List<ChatMessage> messages) {
        if (client == null || model == null || model.isBlank()) return 0;
        return replyBudgetTokens(client.getMaxModelLen(model), estimateRequestTokens(model, messages, List.of()),
                maxReplyTokens);
    }

    /**
     * What a server's context-length refusal says, when it says it: the window, and how many tokens the
     * prompt really took. Read from the forms the servers here write, e.g. {@code maximum context length is
     * 262144 tokens: ... (7 prompt tokens plus max_tokens 262144)} and vLLM's {@code (42603 in the messages,
     * 224982 in the completion)}.
     *
     * @param window       the model's context length, or {@code -1} when the message does not say
     * @param promptTokens the prompt's real token count, or {@code -1} when the message does not say
     */
    record ContextOverflow(int window, int promptTokens) {
        private static final java.util.regex.Pattern WINDOW =
                java.util.regex.Pattern.compile("maximum context length is (\\d+)");
        private static final java.util.regex.Pattern PROMPT = java.util.regex.Pattern.compile(
                "(\\d+) prompt tokens|(\\d+) in the messages|(\\d+) input tokens|\"input_tokens\"\\s*:\\s*(\\d+)");

        static ContextOverflow parse(String message) {
            if (message == null) return new ContextOverflow(-1, -1);
            java.util.regex.Matcher w = WINDOW.matcher(message);
            int window = w.find() ? Integer.parseInt(w.group(1)) : -1;
            java.util.regex.Matcher p = PROMPT.matcher(message);
            int prompt = -1;
            if (p.find()) {
                for (int g = 1; g <= p.groupCount(); g++) {
                    if (p.group(g) != null) { prompt = Integer.parseInt(p.group(g)); break; }
                }
            }
            return new ContextOverflow(window, prompt);
        }
    }

    /** @return the estimated token count of the whole history */
    private int estimateHistoryTokens() {
        int sum = 0;
        for (ChatMessage m : history) sum += ContextBudget.estimateMessageTokens(contentOf(m));
        return sum;
    }

    /**
     * The text a message contributes to the request. A tool-call request carries no prose, so its
     * size is the serialized calls; an image is sent as a data URL, which is part of the message's
     * size even though it is not text the model reads as words.
     *
     * @param m one history message
     * @return the text whose length stands for that message's size
     */
    private static String contentOf(ChatMessage m) {
        return switch (m) {
            case ChatMessage.User u -> u.hasImages()
                    ? u.content() + String.join("", u.imageDataUrls())
                    : u.content();
            case ChatMessage.Assistant a -> a.content();
            case ChatMessage.System s -> s.content();
            case ChatMessage.ToolResult r -> r.content();
            case ChatMessage.ToolCallRequest t -> {
                StringBuilder b = new StringBuilder(t.content() == null ? "" : t.content());
                for (ChatMessage.ToolCallRequest.ToolCall c : t.toolCalls()) {
                    b.append(c.name()).append(c.arguments());
                }
                yield b.toString();
            }
        };
    }

    @Override
    public void cancel() {
        // The turn's cancel scope ends this provider's request and tool call: each registers what closes it there,
        // so there is nothing to interrupt here.
    }

    private void trimHistory() {
        // Remove the oldest messages after the system message (keep at least the last one)
        int keep = !history.isEmpty() && history.getFirst() instanceof ChatMessage.System ? 3 : 2;
        if (history.size() > keep) evictOldest();
        if (history.size() > keep) evictOldest();
    }

    /**
     * One completion, outside the conversation: same server and model, but nothing is added to
     * {@link #history} and no {@code ChatEvent} is emitted.
     *
     * <p>{@link #sendPrompt} cannot serve this. It carries the conversation's history, streams
     * into the browser and holds the provider's session, so calling it ten times in parallel to
     * summarise ten web pages would interleave ten answers into one conversation. Summarising a
     * page is not part of the conversation; it is how one observation is made small enough to put
     * into it ({@code WebPageSummarizer}).
     *
     * @param prompt the whole instruction, standing on its own
     * @return the reply text, or {@code null} when the call failed
     */
    public String completeOutsideConversation(String prompt) {
        return completeOutsideConversation(prompt, CancelScope.NEVER);
    }

    /**
     * As {@link #completeOutsideConversation(String)}, ended by {@code scope} when it is cancelled: the request is closed, and
     * the answer is {@code null}.
     */
    public String completeOutsideConversation(String prompt, CancelScope scope) {
        OpenAiCompatClient client = clientForCompletionOutsideConversation();
        if (client == null) {
            return null;
        }
        List<ChatMessage> oneShot = List.of(new ChatMessage.User(prompt));
        OpenAiCompatClient.NonStreamingResponse response = client.sendNonStreaming(
                currentModel(), oneShot, true, maxTokensFor(client, currentModel(), oneShot), List.of(), null, scope);
        String reason = response.finishReason();
        if (reason != null && reason.startsWith("error")) {
            return null;
        }
        return response.content();
    }

    /** Every OpenAI-compatible server answers a request that belongs to no conversation. */
    @Override
    public boolean answersOneOffs() { return true; }

    /**
     * {@inheritDoc} A question nobody waits for runs as a BACKGROUND job where the server is the GPU broker, so it gives
     * way to the calls a person waits for and is not cut off; any other server answers it as an ordinary completion.
     */
    @Override
    public OneOffCall prepareOneOff(OneOffRequest request) {
        boolean named = request.model() != null && !request.model().isBlank();
        String model = named ? request.model() : servedModel();
        OpenAiCompatClient client = model == null ? null : clientServing(model);
        if (client == null) return null;
        List<ChatMessage> oneShot = List.of(new ChatMessage.User(request.prompt()));
        int maxTokens = maxTokensFor(client, model, oneShot);
        if (request.onDelta() != null) {
            return new OneOffCall(model, () -> stream(client, model, oneShot, maxTokens, request.onDelta()));
        }
        return new OneOffCall(model, () -> {
            OpenAiCompatClient.NonStreamingResponse response = request.backgroundSubmitter() == null
                    ? client.sendNonStreaming(model, oneShot, true, maxTokens, List.of(), null, CancelScope.NEVER)
                    : client.sendNonStreamingAsBackgroundJob(model, oneShot, true, maxTokens,
                            request.backgroundSubmitter(), CancelScope.NEVER);
            String reason = response.finishReason();
            return reason != null && reason.startsWith("error") ? null : response.content();
        });
    }

    /**
     * A model some server really offers: {@link #currentModel} when it is one of them, otherwise the first one offered.
     * A configured name alone does not count: where no server answers, the caller has to look for another provider.
     *
     * @return the model, or {@code null} when no server has offered any
     */
    private String servedModel() {
        if (!isServed(currentModel())) getAvailableModels();
        String current = currentModel();
        if (isServed(current)) return current;
        return clients.stream().flatMap(c -> c.getCachedModels().stream()).findFirst().orElse(null);
    }

    private boolean isServed(String model) {
        return model != null && clients.stream().anyMatch(c -> c.servesModel(model));
    }

    /** The client of a model named by the caller; the servers are asked for their models when none is known to serve it. */
    private OpenAiCompatClient clientServing(String model) {
        if (!isServed(model)) getAvailableModels();
        return selectClient(model);
    }

    /**
     * One completion from exactly the given messages, outside the conversation. The history, the
     * agent loop's instruction text and the tool list are not part of the request; only the
     * messages, the model and the thinking switch are. Safe to call while a turn is running: it
     * touches neither {@link #history} nor the provider's session.
     */
    @Override
    public com.scivicslab.chatui.core.provider.OneShotReply completeFromMessages(
            String messagesJson, String model, Boolean noThink) {
        List<ChatMessage> messages;
        try {
            messages = RequestMessagesJson.parse(messagesJson);
        } catch (IllegalArgumentException e) {
            return com.scivicslab.chatui.core.provider.OneShotReply.refused(e.getMessage());
        }
        if (messages.isEmpty()) {
            return com.scivicslab.chatui.core.provider.OneShotReply.refused("messages is empty");
        }
        boolean named = model != null && !model.isBlank();
        OpenAiCompatClient client = named ? selectClient(model) : clientForCompletionOutsideConversation();
        String useModel = named ? model : currentModel();
        if (client == null || useModel == null || useModel.isBlank()) {
            return com.scivicslab.chatui.core.provider.OneShotReply.refused("no server available for the model");
        }
        String[] sent = {null};   // set by the request-body listener, which the client calls on this thread before it sends
        OpenAiCompatClient.NonStreamingResponse response = client.sendNonStreaming(
                useModel, messages, noThink == null || noThink, maxTokensFor(client, useModel, messages), List.of(), body -> sent[0] = body);
        String reason = response.finishReason();
        if (reason != null && reason.startsWith("error")) {
            return new com.scivicslab.chatui.core.provider.OneShotReply(null, sent[0], reason);
        }
        return new com.scivicslab.chatui.core.provider.OneShotReply(response.content(), sent[0], null);
    }

    /**
     * One completion with the reply handed over as it is generated, on the calling thread. Used where a person waits
     * for the whole text, such as a translation of a long message: the first words appear after a fraction of a second
     * instead of after the last token.
     *
     * @return the whole reply, or {@code null} when the call failed or the reply was empty
     */
    private static String stream(OpenAiCompatClient client, String model, List<ChatMessage> messages, int maxTokens,
                                 Consumer<String> onDelta) {
        try {
            return client.sendPrompt(model, messages, true, maxTokens, new OpenAiCompatClient.StreamCallback() {
                @Override public void onDelta(String content) { onDelta.accept(content); }
                @Override public void onComplete(long durationMs, String finishReason) { }
                @Override public void onError(String message) {
                    logger.warning("Completion outside the conversation failed: " + message);
                }
            });
        } catch (ContextLengthExceededException e) {
            logger.warning("Completion outside the conversation exceeded the context length");
            return null;
        }
    }

    /**
     * The client that serves {@link #currentModel}, once the model is known; {@code null} when no
     * model is known or no server offers it.
     */
    private OpenAiCompatClient clientForCompletionOutsideConversation() {
        // Resolve the model first, the way sendPrompt does. A caller that runs before any prompt
        // has been sent finds currentModel still unset, and selectClient then hands back whichever
        // client is first, which is asked for a model named "" and answers an error. Observed on
        // the activity summary, which is asked for as soon as the process is up
        // (ActivitySummary_260905_oo01).
        if (currentModel() == null || currentModel().isBlank() || currentModel().equals("default")) {
            getAvailableModels();
        }
        if (currentModel() == null || currentModel().isBlank() || currentModel().equals("default")) {
            return null;
        }
        return selectClient(currentModel());
    }

    /**
     * Whether the server stopped because a token limit was reached rather than because the model
     * had finished. Such a reply ends mid-sentence, so the text is not the answer to anything --
     * and when it holds a tool call, the closing tag never arrived and no tool runs either
     * ({@code RunawayGenerationLimits_260915_oo01}).
     *
     * @param finishReason what the server reported, or {@code null} when it reported nothing
     */
    static boolean wasCutOff(String finishReason) {
        return "length".equals(finishReason);
    }

    private OpenAiCompatClient selectClient(String model) {
        // Try to find a client that serves this model (using cached model list)
        for (OpenAiCompatClient client : clients) {
            if (client.servesModel(model)) return client;
        }
        // Fall back to first available client
        return clients.isEmpty() ? null : clients.get(0);
    }

    private static String extractHost(String url) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            if (host == null) return url;
            return uri.getPort() > 0 ? host + ":" + uri.getPort() : host;
        } catch (Exception e) {
            return url;
        }
    }
}
