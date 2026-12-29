package com.scivicslab.chatui.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.core.provider.PersistedLog;
import com.scivicslab.chatui.core.provider.ProviderCapabilities;
import com.scivicslab.chatui.core.provider.ProviderContext;
import com.scivicslab.chatui.core.rest.ChatEvent;
import com.scivicslab.chatui.core.rest.ModelUsage;
import com.scivicslab.chatui.core.rest.TokenUsage;
import com.scivicslab.chatui.kernel.EventQueue;
import com.scivicslab.chatui.kernel.StateOwner;
import com.scivicslab.chatui.plugin.ConversationMcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Codex as a conversation's provider ({@code CliHarnessProvider_260912_oo01},
 * {@code CodexOnAppServer_261229_oo01}).
 *
 * <p>A conversation has one {@code codex app-server} process, started at its first prompt and kept for the prompts that
 * follow, and one Codex thread, whose id is what this provider keeps — in memory and in its session file. A process
 * started for a conversation that already has a thread resumes it. Each prompt is one {@code turn/start}; the turn's text,
 * tool calls and token counts come back as notifications, and {@code turn/completed} is its end.</p>
 *
 * <p>A turn that is stopped, by the person or because the conversation's turn ended while Codex waited on a call, is
 * interrupted and its process ended; the next prompt starts another process and resumes the thread.</p>
 *
 * <p>A process that fails shows its stderr and still ends the turn. A thread Codex no longer has is replaced by a fresh
 * one, once, and a model Codex does not accept by Codex's own default, once. The {@code /model} and {@code /effort} commands
 * set the model and the reasoning effort of the turns that follow, {@code /compact} has Codex compact the thread; an
 * image data URL is written to a temporary file whose path goes with the prompt.</p>
 *
 * <p>Codex runs its own tools: its command executions, file changes, web searches and MCP calls are reported
 * as {@code tool_use}/{@code tool_result} events for the conversation to record. Codex has no
 * switch that disables those tools, so this provider only exists with the harness tool
 * set.</p>
 */
public class CodexProvider implements LlmProvider {

    private static final Logger logger = Logger.getLogger(CodexProvider.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static final String ID = "codex";

    /** Shared because every conversation sees the same Codex installation and account. */
    private static final CodexModelCatalog MODEL_CATALOG = new CodexModelCatalog();

    /** How long Codex may take to answer one request; a turn itself has no limit. */
    private static final long ANSWER_MS = 120_000;

    /** How long an interrupted turn may take to end before its process is destroyed. */
    private static final long INTERRUPT_MS = 5_000;

    /** How long the end of a stopped process is waited for; it is destroyed well before. */
    private static final long EXIT_MS = 15_000;

    private final Path sessionFile;
    private final Path workingDir;
    private final String sandbox;
    private final ConversationMcp mcp;
    private final List<String> commandPrefix;
    /**
     * What several threads share: the turn's events and the calls it parks, the process and the turn it runs, the flags the
     * cancel and the turn read, and the session's settings. A plain object for one owner, an actor: the reader of the
     * process's output tells it, the turn waits on it, and the conversation's cancel and answers go through it.
     */
    static final class CodexState {
        /** The turn's events and the calls it parks, in the order they happen. */
        final EventQueue<StreamEvent> events = new EventQueue<>();
        /** Calls to chat-ui's tools the turn waits on, by the id of their {@link StreamEvent#parkedCall} event. */
        final Map<String, CompletableFuture<String>> parked = new java.util.LinkedHashMap<>();
        long seq;
        /** The ids of the turn's calls to the conversation's own tools, whose results are not passed on. */
        final Set<String> ownToolUseIds = new java.util.HashSet<>();
        /** The turn is parked on calls: {@link #sendPrompt} returned before its end. */
        boolean suspended;
        /** Set by {@link #cancel}: a turn the person stopped shows no failure of its own. */
        boolean cancelled;
        /** Counted up by each cancel: a turn whose start began before a cancel sees it and is stopped. */
        long cancels;
        /** A prompt is being answered, also while it is parked; a {@code /compact} is refused then. */
        boolean answering;
        /** Pending while Codex compacts the thread; a prompt waits for it. */
        CompletableFuture<Void> compaction = CompletableFuture.completedFuture(null);

        /** The conversation's process, or {@code null}. */
        CodexAppServer server;
        /** The number of the latest process; what an older one still says is dropped. */
        long runId;
        /** The process is being ended, so no turn may start on it. */
        boolean stopping;
        /** The API key and the instructions the process and its thread were opened with: others need another process. */
        String startedWithKey;
        String startedWithInstructions;
        /** The thread open in the process, or {@code null} before one is. */
        String openThread;
        /** A turn was asked for and Codex has not yet said which. */
        boolean awaitingTurn;
        /** The running turn, or {@code null}. */
        String turnId;
        CodexEventParser parser = new CodexEventParser();
        /** The model the open thread began with, used when none is chosen. */
        String threadModel;
        /** The effort of the last turn, which Codex keeps for the next unless told another. */
        String sentEffort;
        /** The context window Codex reported with the last answer, or {@code -1}. */
        int window = -1;

        /** The session's settings: any thread writes and reads them by messages to the owner. */
        String model;
        String effort;
        String threadId;
        String developerInstructions;
        /** The API key of the last prompt, which {@code /compact} uses too. */
        String lastApiKey;
        /** The turn's image files, kept while the turn goes on, also while it is parked on calls; the cancel closes them too. */
        PreparedImages heldImages;

        boolean inTurn() { return awaitingTurn || turnId != null; }

        /** Whether the process can take the next turn of this conversation, or open its thread. */
        boolean usable(String apiKey) {
            return server != null && server.isAlive() && !stopping && Objects.equals(startedWithKey, apiKey)
                    && (openThread == null
                    || openThread.equals(threadId) && Objects.equals(startedWithInstructions, developerInstructions));
        }

        /** Makes ready for the events of a turn about to be asked for. */
        void beginTurn() {
            events.clear();
            ownToolUseIds.clear();
            parser = new CodexEventParser();
            turnId = null;
            awaitingTurn = true;
        }

        /** Takes a notification of process {@code run}: only those of the running turn become events. */
        void receive(long run, JsonNode notification) {
            if (run != runId) return;
            JsonNode params = notification.path("params");
            if (!params.path("threadId").asText("").equals(openThread)) return;
            String method = notification.path("method").asText("");
            String turn = params.path("turnId").asText(params.path("turn").path("id").asText(""));
            if (method.equals("turn/started") && awaitingTurn) {
                awaitingTurn = false;
                turnId = turn;
            }
            if (turnId == null || !turnId.equals(turn)) return;
            parser.parse(notification).forEach(events::offer);
            if (method.equals("turn/completed")) {
                turnId = null;
                if (stopping) server.stop();
            }
        }

        /** Process {@code run} has ended. */
        void closed(long run) {
            if (run != runId) return;
            awaitingTurn = false;
            turnId = null;
            openThread = null;
            events.offer(StreamEvent.text(OUTPUT_CLOSED, null));
        }

        CompletableFuture<String> park(String name, String argumentsJson) {
            CompletableFuture<String> result = new CompletableFuture<>();
            if (turnId == null || stopping) {
                result.complete("error: no turn of this conversation is running, so the call was not run");
                return result;
            }
            String id = "chat-ui-call-" + (++seq);
            parked.put(id, result);
            events.offer(StreamEvent.parkedCall(id, name, argumentsJson));
            return result;
        }
    }

    private final StateOwner<CodexState> state = new StateOwner<>("codex-run", new CodexState());

    /** The errors the turn reported, shown when it ends unless it is retried; the turn's own thread alone uses it. */
    private final Set<String> turnErrors = new LinkedHashSet<>();
    /** Codex said that it has no such model as the turn's. */
    private boolean modelRefused;
    /** The input of the turn's first request to the model, with the output of all its requests; {@code null} before the first. */
    private TokenUsage turnUsage;
    private long turnStartedAt;
    /** The cancels counted when this turn began: a cancel after that is one that came during the turn's start. */
    private long turnCancels;
    /** For a test: run when the turn has counted the cancels so far. */
    Runnable startBegan;

    // The session's settings are the owner's: a write from any thread (the conversation's /model path, the turn's own
    // thread-id update) and a read from any thread (the model shown by a page, the request the turn builds) are messages.
    private String model() { return state.ask(s -> s.model); }

    private String effort() { return state.ask(s -> s.effort); }

    private String threadId() { return state.ask(s -> s.threadId); }

    private void putModel(String value) {
        state.run(s -> {
            if (!Objects.equals(s.model, value)) s.window = -1;
            s.model = value;
        });
    }

    private void putEffort(String value) { state.run(s -> s.effort = value); }

    private void putThreadId(String value) { state.run(s -> s.threadId = value); }

    /** The model the turns run with: the chosen one, or the one Codex opened the thread with. */
    private String resolvedModel() { return state.ask(s -> s.model != null ? s.model : s.threadModel); }

    /** For a test: whether a codex process is held. */
    boolean processAlive() {
        CodexAppServer server = state.ask(s -> s.server);
        return server != null && server.isAlive();
    }

    private boolean isCancelled() {
        return state.ask(s -> s.cancelled);
    }

    /**
     * @param settings   process-wide harness settings
     * @param projectId  owning project's id, part of the session file name
     * @param chatId     conversation id, part of the session file name
     * @param workingDir the directory Codex works in, or {@code null} for this process's own
     */
    public CodexProvider(HarnessSettings settings, String projectId, String chatId, Path workingDir) {
        this(settings, projectId, chatId, workingDir, (ConversationMcp) null);
    }

    /**
     * @param settings   process-wide harness settings
     * @param projectId  owning project's id, part of the session file name
     * @param chatId     conversation id, part of the session file name
     * @param workingDir the directory Codex works in, or {@code null} for this process's own
     * @param mcp        chat-ui's MCP server for this conversation: Codex calls the conversation's tools there, and
     *                   the calls are parked into the conversation's agent loop; {@code null} leaves the
     *                   conversation's tools to the {@code <invoke>} text (tasks/todo.md, "Shrinking the composed
     *                   prompt")
     */
    public CodexProvider(HarnessSettings settings, String projectId, String chatId, Path workingDir,
                         ConversationMcp mcp) {
        this(settings, projectId, chatId, workingDir, mcp, List.of("codex"));
    }

    /** As the public constructor, running {@code binary} instead of {@code codex}: a test's fake CLI. */
    CodexProvider(HarnessSettings settings, String projectId, String chatId, Path workingDir,
                  ConversationMcp mcp, String binary) {
        this(settings, projectId, chatId, workingDir, mcp, List.of(binary));
    }

    /** As the public constructor, running {@code commandPrefix} instead of {@code codex}: a test's fake CLI. */
    CodexProvider(HarnessSettings settings, String projectId, String chatId, Path workingDir,
                  List<String> commandPrefix) {
        this(settings, projectId, chatId, workingDir, null, commandPrefix);
    }

    private CodexProvider(HarnessSettings settings, String projectId, String chatId, Path workingDir,
                          ConversationMcp mcp, List<String> commandPrefix) {
        this.commandPrefix = List.copyOf(commandPrefix);
        this.sessionFile = settings.sessionFile(projectId, chatId, ID);
        this.workingDir = workingDir;
        this.sandbox = settings.codexSandbox();
        putModel(blankToNull(settings.codexModel()));
        this.mcp = mcp;
        restoreSession();
    }

    /**
     * What Codex is told at the top of a turn's first prompt
     * ({@code HarnessPrefaceAndToolSplit_260912_oo01}): its own shell and file tools stay usable,
     * and the conversation's listed tools — web search among them, which Codex may lack — are
     * called with the {@code <invoke>} format.
     */
    static final String PREFACE = """
            You are running inside Codex, your own coding harness, but in this conversation you are a \
            general assistant: any topic is in scope, not only code. Your harness runs shell commands and \
            edits files itself. Use those directly, the way you always do, whenever they fit the \
            task. The tools listed below are this conversation's own tools, called only with the \
            <invoke> format described next; web_search and fetch among them reach the web even when \
            your harness cannot, and this conversation records what they return.

            Rule for the outside world: when answering needs current information — weather, news, prices, \
            schedules, anything that changes over time — you MUST get it from the web, either with your own \
            web search or with this conversation's web_search, before answering. You do have web access \
            here; never reply that you cannot access the web or tell the user to look it up themselves.

            """;

    /**
     * What Codex is told about itself when the conversation's tools come over MCP. It is part of the system
     * message, given as the thread's {@code developerInstructions} and kept out of its history.
     */
    static final String MCP_PREFACE = """
            You are running inside Codex, your own coding harness, but in this conversation you are a \
            general assistant: any topic is in scope, not only code. Your harness runs shell commands and \
            edits files itself. Use those directly, the way you always do, whenever they fit the \
            task. This conversation's own tools are the tools of the MCP server "chat-ui"; web_search \
            and fetch among them reach the web even when your harness cannot, and this conversation \
            records what they return.

            Rule for the outside world: when answering needs current information — weather, news, prices, \
            schedules, anything that changes over time — you MUST get it from the web, either with your own \
            web search or with this conversation's web_search, before answering. You do have web access \
            here; never reply that you cannot access the web or tell the user to look it up themselves.

            """;

    @Override public String promptPreface() { return mcp != null ? MCP_PREFACE : PREFACE; }

    @Override public String id() { return ID; }
    @Override public String displayName() { return "Codex"; }
    @Override
    public List<ModelEntry> getAvailableModels() {
        CodexModelCatalog.Snapshot snapshot = MODEL_CATALOG.snapshot();
        if (model() == null && snapshot.defaultModel() != null) {
            putModel(snapshot.defaultModel());
        }
        return snapshot.models();
    }
    @Override public ProviderCapabilities capabilities() { return ProviderCapabilities.CODEX_CLI; }
    @Override public String getCurrentModel() { return state.ask(s -> s.model); }
    @Override public void setModel(String model) { putModel(blankToNull(model)); }
    @Override public String getEffort() { return effort(); }
    @Override public void setEffort(String effort) { putEffort(blankToNull(effort)); }
    /** The window Codex reported with its last answer; {@code -1} before the first answer of the model. */
    @Override public int contextWindowTokens() { return state.ask(s -> s.window); }
    @Override public String getSessionId() { return state.ask(s -> s.threadId); }
    @Override public String detectEnvApiKey() { return System.getenv("OPENAI_API_KEY"); }

    /** The conversation's history as Codex keeps it, read with a process of its own. */
    @Override
    public PersistedLog persistedLog(int limit, long before) {
        return new CodexThreadLog(sessionFile, launch(plainCommand(), null)).read(limit, before);
    }

    @Override
    public void cancel() {
        state.run(s -> {
            s.cancels++;
            s.cancelled = true;
            if (s.suspended) s.answering = false;
            s.suspended = false;
        });
        closeImages();
        stopProcess();
        answerAllParked();
    }

    /**
     * Ends the conversation's process, without waiting for that: a running turn is interrupted first, so that Codex
     * writes its end into the thread, and {@link CodexState#receive} stops the process at the turn's end.
     */
    private void stopProcess() {
        record Running(CodexAppServer server, String threadId, String turnId) { }
        Running running = state.ask(s -> {
            if (s.server == null) return null;
            s.stopping = true;
            return new Running(s.server, s.openThread, s.turnId);
        });
        if (running == null || !running.server().isAlive()) return;
        if (running.turnId() == null) {
            running.server().stop();
        } else {
            running.server().request("turn/interrupt", MAPPER.createObjectNode()
                    .put("threadId", running.threadId()).put("turnId", running.turnId()));
            running.server().destroyAfter(INTERRUPT_MS);
        }
        logger.info("codex process stopped");
    }

    // ---- Tools over chat-ui's MCP server, parked into the conversation's agent loop ----

    @Override public boolean callsToolsByDefinition() { return mcp != null; }
    @Override public boolean parksToolCalls() { return mcp != null; }

    @Override
    public CompletableFuture<String> parkToolCall(String name, String argumentsJson) {
        return state.ask(s -> s.park(name, argumentsJson));
    }

    @Override
    public void addToolResults(List<ToolCallResult> results) {
        for (ToolCallResult r : results) answer(r.callId(), r.content());
    }

    /**
     * The conversation's turn has ended. Calls still parked receive {@link CliProcess#TURN_ENDED}, and a Codex turn still
     * going is stopped; the thread is kept, and the next prompt resumes it. A process with no turn going stays for the
     * next prompt.
     */
    @Override
    public void endTurn() {
        boolean going = state.ask(s -> {
            if (s.suspended) s.answering = false;
            s.suspended = false;
            return s.inTurn();
        });
        closeImages();
        if (going) stopProcess();
        answerAllParked();
    }

    /** The system message goes in the thread's {@code developerInstructions}: it is not part of the history. */
    @Override
    public void setSystemMessage(String text) {
        state.run(s -> s.developerInstructions = text);
    }

    private void answer(String callId, String text) {
        CompletableFuture<String> call = state.ask(s -> s.parked.remove(callId));
        if (call != null) call.complete(text);
    }

    private void answerAllParked() {
        for (String id : state.ask(s -> List.copyOf(s.parked.keySet()))) answer(id, CliProcess.TURN_ENDED);
    }

    /** The type of the event that says the process has ended. */
    private static final String OUTPUT_CLOSED = "output_closed";

    @Override
    public void sendPrompt(String prompt, String requestedModel, Consumer<ChatEvent> emitter, ProviderContext ctx) {
        if (requestedModel != null && !requestedModel.isBlank()) putModel(requestedModel);
        if (state.ask(s -> s.suspended)) {
            // A turn parked on calls to the conversation's tools goes on where it stopped: the calls' results were
            // just given, and the blank prompt adds nothing. Only a turn's start can be retried, so there is no
            // retry here.
            TurnEnd end = readTurn(emitter, ctx.onActivity());
            if (end != null) finishTurn(end, emitter);
            return;
        }
        state.ask(s -> {
            s.answering = true;
            return s.compaction;
        }).join();
        beginAnswer();
        if (startBegan != null) startBegan.run();
        state.run(s -> s.lastApiKey = ctx.apiKey());
        boolean mayRetrySession = threadId() != null;
        boolean mayRetryModel = model() != null;
        closeImages();
        try {
            PreparedImages prepared = PreparedImages.from(ctx.imageDataUrls());
            state.run(s -> s.heldImages = prepared);
        } catch (IOException e) {
            logger.log(Level.WARNING, "codex image could not be prepared", e);
            finishTurn(TurnEnd.failed("Codex image could not be prepared: " + e.getMessage()), emitter);
            return;
        }
        while (true) {
            TurnEnd end = runTurn(ctx.apiKey(), "turn/start", server -> turnParams(server, prompt), emitter, ctx.onActivity());
            if (end == null) return; // parked: the turn goes on in a later call of this method
            if (!isCancelled() && mayRetryModel && end.isUnsupportedModel()) {
                logger.warning("Selected Codex model is unavailable; retrying with Codex's default model");
                putModel(defaultModel());
                mayRetryModel = false;
                emitter.accept(ChatEvent.thinking("Selected model is unavailable. Using the Codex default..."));
                continue;
            }
            if (!isCancelled() && mayRetrySession && end.isStaleSession()) {
                logger.warning("Codex thread is no longer available; retrying as a new thread");
                clearSession();
                mayRetrySession = false;
                emitter.accept(ChatEvent.thinking("Session expired. Starting a new Codex session..."));
                continue;
            }
            finishTurn(end, emitter);
            return;
        }
    }

    private void beginAnswer() {
        turnCancels = state.ask(s -> {
            s.cancelled = false;
            return s.cancels;
        });
        turnStartedAt = System.nanoTime();
        turnUsage = null;
    }

    /** What a request's parameters need the process for; it may ask Codex first. */
    @FunctionalInterface
    private interface Params {
        ObjectNode of(CodexAppServer server) throws IOException;
    }

    /**
     * Has Codex run one turn on the conversation's thread and reads it.
     *
     * @param method the request that starts the turn; Codex answers it at once and runs the turn after
     * @return how the turn ended, or {@code null} when it is parked on calls to the conversation's tools
     */
    private TurnEnd runTurn(String apiKey, String method, Params params, Consumer<ChatEvent> emitter, Runnable onActivity) {
        turnErrors.clear();
        modelRefused = false;
        try {
            CodexAppServer server = openThread(apiKey);
            ObjectNode request = params.of(server);
            state.run(CodexState::beginTurn);
            server.call(method, request, ANSWER_MS);
        } catch (CodexAppServer.Refused e) {
            state.run(s -> s.awaitingTurn = false);
            return TurnEnd.failed(e.getMessage());
        } catch (IOException e) {
            logger.log(Level.WARNING, "codex could not run " + method, e);
            return failure(e.getMessage());
        }
        return readTurn(emitter, onActivity);
    }

    /** The process did not answer: ends it, and tells by its stderr why when it ended by itself. */
    private TurnEnd failure(String message) {
        CodexAppServer server = state.ask(s -> s.server);
        if (server == null) return TurnEnd.failed(message);
        CodexAppServer.End own = server.awaitEnd(1_000);
        if (own != null) return new TurnEnd(false, own.exitCode(), own.stderr(), List.of(), false);
        stopProcess();
        server.awaitEnd(EXIT_MS);
        return TurnEnd.failed(message);
    }

    /** @return the conversation's process with its thread open in it; both are started when there are none to go on with */
    private CodexAppServer openThread(String apiKey) throws IOException {
        long cancels = turnCancels;
        CodexAppServer server = state.ask(s -> s.usable(apiKey) && s.cancels == cancels ? s.server : null);
        if (server == null) server = startProcess(apiKey);
        if (state.ask(s -> s.openThread) != null) return server;

        record Opening(String threadId, String model, String instructions) { }
        Opening opening = state.ask(s -> new Opening(s.threadId, s.model, s.developerInstructions));
        ObjectNode params = MAPPER.createObjectNode().put("approvalPolicy", "never").put("sandbox", sandbox);
        if (workingDir != null) params.put("cwd", workingDir.toString());
        if (opening.model() != null) params.put("model", opening.model());
        if (opening.instructions() != null && !opening.instructions().isBlank()) {
            params.put("developerInstructions", opening.instructions());
        }
        JsonNode opened;
        if (opening.threadId() == null) {
            opened = server.call("thread/start", params, ANSWER_MS);
        } else {
            opened = server.call("thread/resume", params.put("threadId", opening.threadId()).put("excludeTurns", true), ANSWER_MS);
        }
        String id = opened.path("thread").path("id").asText("");
        if (id.isEmpty()) throw new IOException("Codex opened a thread without an id");
        state.run(s -> {
            s.openThread = id;
            s.startedWithInstructions = opening.instructions();
            s.threadModel = blankToNull(opened.path("model").asText(""));
            s.sentEffort = blankToNull(opened.path("reasoningEffort").asText(""));
        });
        saveSession(id);
        return server;
    }

    /** Ends the process there is, waits for that, and starts another; a cancel that came meanwhile stops the new one. */
    private CodexAppServer startProcess(String apiKey) throws IOException {
        CodexAppServer old = state.ask(s -> s.server);
        if (old != null) {
            stopProcess();
            if (old.awaitEnd(EXIT_MS) == null) throw new IOException("the previous codex process did not end");
        }
        long run = state.ask(s -> {
            s.server = null;
            s.openThread = null;
            s.stopping = false;
            return ++s.runId;
        });
        List<String> cmd = buildCommand();
        logger.fine(() -> "Starting codex: " + String.join(" ", cmd));
        CodexAppServer server;
        try {
            server = CodexAppServer.start(launch(cmd, apiKey), n -> state.tell(s -> s.receive(run, n)),
                    () -> state.tell(s -> s.closed(run)));
        } catch (IOException e) {
            throw new IOException("codex could not be started: " + e.getMessage(), e);
        }
        // The process is the owner's from now on. A cancel that came while it was being started is not lost: the owner counts
        // cancels, and a start that began before one stops the process here instead of keeping it.
        long cancels = turnCancels;
        CodexAppServer started = server;
        boolean kept = state.ask(s -> {
            if (s.cancels != cancels) return false;
            s.server = started;
            s.startedWithKey = apiKey;
            return true;
        });
        if (!kept) {
            server.stop();
            server.awaitEnd(EXIT_MS);
            throw new IOException("codex was cancelled while it started");
        }
        server.initialize(ANSWER_MS);
        return server;
    }

    private ObjectNode turnParams(CodexAppServer server, String prompt) throws IOException {
        record Turn(String threadId, String model, String effort, String sentEffort, List<Path> images) { }
        Turn turn = state.ask(s -> new Turn(s.openThread, s.model, s.effort, s.sentEffort,
                s.heldImages == null ? List.of() : s.heldImages.paths()));
        String effort = turn.effort();
        // Codex keeps a turn's effort for the turns after it, so going back to "unset" has to name the default.
        if (effort == null && turn.sentEffort() != null) effort = defaultEffort(server, resolvedModel());
        ObjectNode params = MAPPER.createObjectNode().put("threadId", turn.threadId()).put("summary", "auto");
        ArrayNode input = params.putArray("input");
        input.addObject().put("type", "text").put("text", prompt);
        for (Path image : turn.images()) input.addObject().put("type", "localImage").put("path", image.toString());
        if (turn.model() != null) params.put("model", turn.model());
        if (effort != null) params.put("effort", effort);
        String sent = effort;
        state.run(s -> s.sentEffort = sent);
        return params;
    }

    private static JsonNode listedModels(CodexAppServer server) throws IOException {
        return server.call("model/list", MAPPER.createObjectNode().put("limit", 100), ANSWER_MS).path("data");
    }

    /** @return the effort Codex uses for {@code model} when none is asked for, or {@code null} when it does not say */
    private static String defaultEffort(CodexAppServer server, String model) throws IOException {
        for (JsonNode listed : listedModels(server)) {
            if (listed.path("model").asText(listed.path("id").asText("")).equals(model)) {
                return blankToNull(listed.path("defaultReasoningEffort").asText(""));
            }
        }
        return null;
    }

    /** @return the model Codex offers as its default, or {@code null} when it does not say */
    private String defaultModel() {
        CodexAppServer server = state.ask(s -> s.server);
        if (server == null) return null;
        try {
            for (JsonNode listed : listedModels(server)) {
                if (listed.path("isDefault").asBoolean(false)) return blankToNull(listed.path("model").asText(listed.path("id").asText("")));
            }
        } catch (IOException e) {
            logger.log(Level.WARNING, "Codex did not list its models", e);
        }
        return null;
    }

    /**
     * Reads the turn's events until it ends, or until it is parked on calls to the conversation's tools.
     *
     * @return how the turn ended, or {@code null} when it is parked
     */
    private TurnEnd readTurn(Consumer<ChatEvent> emitter, Runnable onActivity) {
        state.run(s -> s.suspended = false);
        CodexAppServer server = state.ask(s -> s.server);
        boolean completed = false;
        try {
            while (true) {
                StreamEvent event = state.poll(s -> s.events, 60_000);
                if (event == null) {
                    if (server.isAlive()) continue;
                    break;
                }
                if (OUTPUT_CLOSED.equals(event.type())) break;
                onActivity.run();
                if ("result".equals(event.type())) {
                    completed = true;
                    break;
                }
                handle(event, emitter);
                if (StreamEvent.PARKED_CALL.equals(event.type())) {
                    // The calls Codex makes alongside this one arrive within a moment; they are handed over
                    // together, as one step's calls.
                    StreamEvent more;
                    while ((more = state.poll(s -> s.events, CliProcess.PARK_SETTLE_MS)) != null) {
                        if (OUTPUT_CLOSED.equals(more.type()) || "result".equals(more.type())) {
                            StreamEvent last = more;
                            state.run(s -> s.events.offer(last));
                            break;
                        }
                        handle(more, emitter);
                    }
                    if (state.ask(s -> {
                        s.suspended = !s.parked.isEmpty();
                        return s.suspended;
                    })) return null;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopProcess();
        }
        // A stopped turn is over when its process is: the next prompt then finds the thread as Codex left it.
        CodexAppServer.End end = !completed || state.ask(s -> s.stopping) ? server.awaitEnd(EXIT_MS) : null;
        answerAllParked();
        return new TurnEnd(completed, end == null ? -1 : end.exitCode(), end == null ? "" : end.stderr(),
                List.copyOf(turnErrors), modelRefused);
    }

    /** Shows what the turn reported and ends it: the errors, then the result with the tokens. */
    private void finishTurn(TurnEnd end, Consumer<ChatEvent> emitter) {
        closeImages();
        if (!isCancelled()) end.shownErrors().forEach(message -> emitter.accept(ChatEvent.error(message)));
        long durationMs = (System.nanoTime() - turnStartedAt) / 1_000_000;
        String model = resolvedModel();
        int window = contextWindowTokens();
        ChatEvent result = ChatEvent.result(threadId(), -1, durationMs, model, false, turnUsage);
        state.run(s -> s.answering = false);
        emitter.accept(window > 0 && model != null ? result.withModelUsage(new ModelUsage(model, window, 0)) : result);
    }

    private void closeImages() {
        PreparedImages images = state.ask(s -> {
            PreparedImages held = s.heldImages;
            s.heldImages = null;
            return held;
        });
        if (images != null) images.close();
    }

    /** Passes one event of the turn on to the conversation. */
    private void handle(StreamEvent event, Consumer<ChatEvent> emitter) {
        switch (event.type()) {
            case "assistant" -> emitter.accept(ChatEvent.delta(event.content()));
            case "thinking" -> emitter.accept(ChatEvent.thinking(event.content()));
            case StreamEvent.PARKED_CALL -> emitter.accept(ChatEvent.toolCall(event.toolUseId(), event.toolName(),
                    event.content() == null ? "{}" : event.content()));
            case "tool_use" -> {
                // A call to the conversation's own tools is reported by the MCP request instead, and recorded once
                // by the conversation as its own step.
                if (event.toolName() != null && event.toolName().startsWith(MCP_TOOL_PREFIX)) {
                    state.run(s -> s.ownToolUseIds.add(event.toolUseId()));
                    return;
                }
                emitter.accept(ChatEvent.toolUse(event.toolUseId(), event.toolName(), event.content()));
            }
            case "tool_result" -> {
                if (state.ask(s -> s.ownToolUseIds.remove(event.toolUseId()))) return;
                emitter.accept(ChatEvent.toolResult(event.toolUseId(),
                        event.content() == null ? "" : event.content(), event.isError()));
            }
            case CodexEventParser.USAGE -> {
                TokenUsage step = event.usage();
                turnUsage = turnUsage == null ? step : new TokenUsage(turnUsage.input(), turnUsage.cacheCreation(),
                        turnUsage.cacheRead(), turnUsage.output() + step.output());
                int window = event.modelUsage().contextWindow();
                if (window > 0) state.run(s -> s.window = window);
            }
            case "error" -> {
                turnErrors.add(event.content());
                if (CodexEventParser.MODEL_NOT_FOUND.equals(event.subtype())) modelRefused = true;
            }
            default -> { }
        }
    }

    /** The prefix of the names {@link CodexEventParser} gives Codex's calls to chat-ui's MCP server. */
    static final String MCP_TOOL_PREFIX = ConversationMcp.SERVER_NAME + "/";

    /** The variable the conversation's MCP key reaches Codex in; the command line would show it to every user. */
    static final String MCP_KEY_VARIABLE = "CHAT_UI_MCP_KEY";

    /**
     * @param cmd    the command line {@link #buildCommand()} made
     * @param apiKey the conversation's API key, or {@code null}
     * @return how the conversation's codex process is started: {@code OPENAI_API_KEY} when a key is set, the conversation's
     *         MCP key when it has chat-ui's MCP server, and the conversation's working directory
     */
    HarnessLaunch launch(List<String> cmd, String apiKey) {
        java.util.Map<String, String> added = new java.util.HashMap<>();
        if (apiKey != null && !apiKey.isBlank()) added.put("OPENAI_API_KEY", apiKey);
        if (mcp != null) added.put(MCP_KEY_VARIABLE, mcp.key());
        return new HarnessLaunch(cmd, List.of(), added, workingDir);
    }

    /** The app-server without the conversation's tools. */
    private List<String> plainCommand() {
        List<String> cmd = new ArrayList<>(commandPrefix);
        cmd.addAll(CodexAppServer.ARGUMENTS);
        return cmd;
    }

    /** The command of the conversation's process. What belongs to the thread or a turn goes in the requests instead. */
    List<String> buildCommand() {
        List<String> cmd = plainCommand();
        if (mcp != null) {
            // https://developers.openai.com/codex/mcp: a streamable HTTP server, its bearer token from an
            // environment variable, its tools run without asking, and a call waits as long as the conversation runs it.
            String server = "mcp_servers." + ConversationMcp.SERVER_NAME + ".";
            cmd.add("-c"); cmd.add(server + "url=" + tomlString(mcp.url()));
            cmd.add("-c"); cmd.add(server + "bearer_token_env_var=" + tomlString(MCP_KEY_VARIABLE));
            cmd.add("-c"); cmd.add(server + "http_headers={" + tomlString(ConversationMcp.SCOPE_HEADER) + "="
                    + tomlString(mcp.scope()) + "}");
            cmd.add("-c"); cmd.add(server + "default_tools_approval_mode=\"approve\"");
            cmd.add("-c"); cmd.add(server + "tool_timeout_sec=86400");
        }
        return cmd;
    }

    /** @return {@code text} as a TOML basic string, which {@code -c} parses */
    static String tomlString(String text) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20 || c == 0x7f) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }

    // ---- Commands typed into the conversation ----

    @Override public boolean isCommand(String input) { return input != null && input.startsWith("/"); }

    /** {@code /compact} is answered by Codex, so the conversation records it as an exchange. */
    @Override
    public boolean isExchangeWithBackend(String input) {
        return input != null && input.trim().split("\\s+", 2)[0].equalsIgnoreCase("/compact");
    }

    /**
     * {@code /model [name]}, {@code /effort [level]}, {@code /session [id]}, {@code /compact},
     * {@code /clear} and {@code /help}. A model
     * named here is used as given: the catalog of {@link #getAvailableModels} only lists what Codex offers, and a
     * name Codex refuses is dropped for its default on the next turn.
     */
    @Override
    public List<ChatEvent> handleCommand(String input) {
        String[] parts = input.trim().split("\\s+", 2);
        String command = parts[0].toLowerCase(Locale.ROOT);
        String arg = parts.length == 2 ? parts[1].trim() : "";
        return switch (command) {
            case "/model" -> {
                if (!arg.isEmpty()) putModel(arg);
                yield List.of(ChatEvent.info(arg.isEmpty() ? "Current model: " + shown(model()) : "Model changed to: " + model()));
            }
            case "/effort" -> handleEffort(arg);
            case "/session" -> {
                if (!arg.isEmpty()) saveSession(arg);
                yield List.of(ChatEvent.info(arg.isEmpty()
                        ? (threadId() == null ? "No active session." : "Current session: " + threadId())
                        : "Session set to: " + threadId()));
            }
            case "/compact" -> compact();
            case "/clear" -> {
                cancel();
                clearSession();
                yield List.of(ChatEvent.info("Session cleared. Starting fresh conversation."));
            }
            case "/help", "/?" -> List.of(ChatEvent.info("""
                    Available commands:
                      /help, /?          Show this help
                      /model [name]      Show or change the model
                      /effort [level]    Show or change reasoning effort
                      /session [id]      Show or set the Codex thread ID
                      /compact           Have Codex compact the conversation so far
                      /clear             Start a fresh Codex conversation"""));
            default -> List.of(ChatEvent.error("Unknown command: " + command + " (type /help for available commands)"));
        };
    }

    private List<ChatEvent> handleEffort(String arg) {
        if (arg.isEmpty()) return List.of(ChatEvent.info("Current effort: " + shown(effort())));
        String value = arg.toLowerCase(Locale.ROOT);
        if (!List.of("low", "medium", "high", "xhigh", "max", "ultra").contains(value)) {
            return List.of(ChatEvent.error("Unknown effort level: " + arg));
        }
        putEffort(value);
        return List.of(ChatEvent.info("Effort changed to: " + effort()));
    }

    /** Has Codex replace the thread's history by a summary of it, and waits until that is done. */
    private List<ChatEvent> compact() {
        CompletableFuture<Void> done = new CompletableFuture<>();
        boolean free = state.ask(s -> {
            if (s.answering || !s.compaction.isDone()) return false;
            s.compaction = done;
            return true;
        });
        if (!free) return List.of(ChatEvent.error("A turn is running. Send /compact when it has finished."));
        try {
            if (threadId() == null) return List.of(ChatEvent.info("No active session."));
            beginAnswer();
            TurnEnd end = runTurn(state.ask(s -> s.lastApiKey), "thread/compact/start",
                    server -> MAPPER.createObjectNode().put("threadId", threadId()), event -> { }, () -> { });
            if (isCancelled()) return List.of(ChatEvent.info("Compaction stopped."));
            // A parked end cannot happen: a compaction calls no tool.
            List<ChatEvent> errors = end == null ? List.of() : end.shownErrors().stream().map(ChatEvent::error).toList();
            return errors.isEmpty() ? List.of(ChatEvent.info("Compacted.")) : errors;
        } finally {
            done.complete(null);
        }
    }

    // ---- Session persistence ----

    private void restoreSession() {
        try {
            if (!Files.exists(sessionFile)) return;
            for (String line : Files.readAllLines(sessionFile)) {
                if (line.startsWith("sessionId=")) putThreadId(blankToNull(line.substring("sessionId=".length()).trim()));
                else if (line.startsWith("model=")) putModel(blankToNull(line.substring("model=".length()).trim()));
                else if (line.startsWith("effort=")) putEffort(blankToNull(line.substring("effort=".length()).trim()));
            }
            if (threadId() != null) logger.info("Restored codex thread " + threadId() + " from " + sessionFile);
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to read session file " + sessionFile, e);
        }
    }

    private void saveSession(String id) {
        if (id == null || id.isBlank()) return;
        putThreadId(id);
        try {
            Files.createDirectories(sessionFile.getParent());
            Files.writeString(sessionFile, "sessionId=" + id + "\nmodel=" + value(model())
                    + "\neffort=" + value(effort()) + "\n");
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to write session file " + sessionFile, e);
        }
    }

    private void clearSession() {
        putThreadId(null);
        try {
            Files.deleteIfExists(sessionFile);
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to delete session file " + sessionFile, e);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String shown(String value) { return value == null ? "unset (Codex default)" : value; }

    private static String value(String value) { return value == null ? "" : value; }

    /**
     * How a turn ended: whether Codex reported its end, how the process ended when it did not, the errors, and whether
     * Codex refused the model.
     */
    private record TurnEnd(boolean completed, int exitCode, String stderr, List<String> errors, boolean modelRefused) {
        static TurnEnd failed(String message) { return new TurnEnd(false, -1, "", List.of(message), false); }

        /** The errors to show; a turn that did not end properly has at least one. */
        List<String> shownErrors() {
            if (completed || !errors.isEmpty()) return errors;
            return List.of(stderr.isBlank()
                    ? "Codex exited before completing the turn (status " + exitCode + ")"
                    : "Codex failed: " + stderr);
        }

        private String text() { return (stderr + "\n" + String.join("\n", errors)).toLowerCase(Locale.ROOT); }

        boolean isStaleSession() {
            String text = text();
            return text.contains("no conversation found") || text.contains("session not found")
                    || text.contains("unable to find session") || text.contains("thread not found")
                    || text.contains("no rollout found for thread id");
        }

        boolean isUnsupportedModel() {
            String text = text();
            return modelRefused || text.contains("model") && (text.contains("not supported")
                    || text.contains("unknown model") || text.contains("model is unavailable"));
        }
    }

    /** The turn's images as files: a data URL is written to a temporary file, whose path goes with the prompt. */
    private record PreparedImages(Path directory, List<Path> paths) implements AutoCloseable {
        static PreparedImages from(List<String> dataUrls) throws IOException {
            if (dataUrls == null || dataUrls.isEmpty()) return new PreparedImages(null, List.of());
            Path dir = Files.createTempDirectory("chat-ui-codex-images-");
            List<Path> paths = new ArrayList<>();
            try {
                for (int i = 0; i < dataUrls.size(); i++) {
                    String dataUrl = dataUrls.get(i);
                    int comma = dataUrl.indexOf(',');
                    if (!dataUrl.startsWith("data:image/") || comma < 0
                            || !dataUrl.substring(0, comma).contains(";base64")) {
                        throw new IOException("Codex image must be a base64 image data URL");
                    }
                    String media = dataUrl.substring(5, dataUrl.indexOf(';'));
                    String extension = switch (media) {
                        case "image/jpeg" -> ".jpg";
                        case "image/gif" -> ".gif";
                        case "image/webp" -> ".webp";
                        default -> ".png";
                    };
                    Path path = dir.resolve("image-" + i + extension);
                    Files.write(path, Base64.getDecoder().decode(dataUrl.substring(comma + 1)));
                    paths.add(path);
                }
                return new PreparedImages(dir, List.copyOf(paths));
            } catch (Exception e) {
                for (Path path : paths) Files.deleteIfExists(path);
                Files.deleteIfExists(dir);
                if (e instanceof IOException io) throw io;
                throw new IOException("Invalid Codex image data", e);
            }
        }

        @Override public void close() {
            try {
                for (Path path : paths) Files.deleteIfExists(path);
                if (directory != null) Files.deleteIfExists(directory);
            } catch (IOException e) {
                logger.log(Level.FINE, "Failed to remove temporary Codex image", e);
            }
        }
    }
}
