package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.kernel.BlockingJob;
import com.scivicslab.chatui.kernel.StateOwner;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Manages a CLI LLM subprocess (claude, codex, etc.) using stream-json I/O.
 *
 * <p>The binary name and API key environment variable are supplied at construction
 * time, making this class usable by both Claude and Codex providers without
 * duplication.</p>
 *
 * <p>With {@code --input-format stream-json}, the process stays alive across turns.
 * {@link #sendPrompt} writes to stdin and returns; a job reads stdout and the events reach the prompt's listener as messages.</p>
 */
public class CliProcess {

    private static final Logger logger = Logger.getLogger(CliProcess.class.getName());

    private static final Pattern ANSI_PATTERN = Pattern.compile(
        "\\x1b\\[[0-9;?]*[a-zA-Z]|\\x1b\\][^\u0007]*\u0007|\\x1b[^\\[\\]].?"
    );

    private final String binary;
    private final String apiKeyEnvVar;
    private final StreamEventParser parser = new StreamEventParser();
    private final Delays delays;

    /** How long a turn may go without an event before it is checked that the process still runs. */
    static final long IDLE_CHECK_MS = 60_000;

    /** How long an autonomous turn may go quiet before its drain ends. */
    static final long AUTONOMOUS_QUIET_MS = 5_000;

    /**
     * The party a prompt's turn reports to. Its methods run as messages of the turn's pump, in the order the turn's events
     * happened; they may call this process's methods, which never wait for the pump.
     */
    public interface TurnListener {
        /** One event of the turn. */
        void onEvent(StreamEvent event);

        /**
         * The turn has ended, or could not start.
         *
         * @param status  0 at the turn's result, {@link #SUSPENDED} when the CLI is parked on calls, -1 when the turn was
         *                interrupted, cancelled, or could not start
         * @param failure why it could not go on: {@link EndedWithoutResult} when the process ended before the turn's
         *                {@code result}, another {@link IOException} when the process could not be started or written to;
         *                {@code null} otherwise
         */
        void onEnd(int status, IOException failure);
    }

    /** The party an autonomous drain reports to; its methods run as messages of the autonomous pump. */
    public interface AutonomousListener {
        /** One event of the autonomous turn. */
        void onEvent(StreamEvent event);

        /** The drain has ended: at the turn's result, when it went quiet, or when it was cancelled. */
        void onEnd(boolean surfaced);
    }

    /**
     * What several threads share of the process: the flags that route its events, the calls the CLI is parked on, the
     * process and its options. It is a plain object for one owner, an actor: the reader of the process's output tells it
     * each event, the conversation's calls change it, and a call to chat-ui's tools parks through it.
     *
     * <p>Events produced while a prompt turn is in flight (between writeUserMessage and the turn's result event) go to the
     * turn's pump and reach the prompt's {@link TurnListener}. Events produced while no prompt is active (the CLI emitting by
     * itself: a background job finishing, a ScheduleWakeup firing) go to the autonomous pump and reach a drain. Routing by
     * {@code turnActive} keeps autonomous output from being mis-delivered as the response to the next prompt.</p>
     *
     * <p>Its messages tell the pumps and never ask them, so a party of a pump may ask this owner.</p>
     */
    final class CliState {
        /**
         * Calls to chat-ui's tools the CLI waits on, by the id of their {@link StreamEvent#parkedCall} event: what the party
         * that waits for the answer does with it (it tells its actor); run once, by {@link CliProcess#answer}.
         */
        final java.util.Map<String, java.util.function.Consumer<String>> parked = new java.util.LinkedHashMap<>();
        long seq;
        /** The turn is parked: its listener was told {@link CliProcess#SUSPENDED} and it has not been resumed. */
        boolean suspended;
        boolean turnActive;
        /** True from the first event of a turn the CLI started by itself until that turn's result. */
        boolean autonomousTurnOpen;
        /** The process's options (model, effort, session id ...): set by the conversation's setters and by the turn. */
        CliConfig config;
        /** The job that reads the process's stdout; it ends when the output closes. */
        BlockingJob<Void> readerJob;
        /** The CLI process, or {@code null} when none runs, and its standard input. */
        Process process;
        OutputStream stdin;
        /** Counted up by each {@link CliProcess#cancel()}: a start that began before a cancel sees it and gives up. */
        long cancels;
        /** The session id of the latest event that carried one: written by the output reader, read by the provider. */
        String lastSessionId;
        /** The model value the running process was started with, so a changed model or window can be seen between turns. */
        String launchedModel;
        /** The number of the interrupted turn {@link CliProcess#endTurn} is ending, 0 when none is. */
        long ending;
        long endings;
        /** How long the ending waits for the interrupted turn's result, for its warning. */
        long endingWaitMs;
        /** A prompt sent while a turn was being ended: it starts when the ending is over. */
        DeferredPrompt afterEnding;
        /** The job that started the latest deferred prompt, for a test. */
        BlockingJob<Void> deferredStart;

        void route(StreamEvent event) {
            boolean isResult = "result".equals(event.type());
            if (!turnActive) {
                autonomousPump.tell(p -> p.offer(event));
                autonomousTurnOpen = !isResult;
            } else if (autonomousTurnOpen) {
                // A prompt was written while the CLI was part-way through a turn it started by itself.
                // The CLI answers the two turns in order, so the events up to the first result still
                // belong to the autonomous turn; the prompt's own events follow.
                autonomousPump.tell(p -> p.offer(event));
                if (isResult) autonomousTurnOpen = false;
            } else {
                turnPump.tell(p -> p.offer(event));
                if (isResult) turnActive = false;
            }
        }

        /** Parks the call; {@code answered} gets the observation, at once when no turn of the conversation is running. */
        void park(String tool, String argumentsJson, java.util.function.Consumer<String> answered) {
            if (!turnActive) {
                // A turn the CLI started by itself (a background job, a wake-up) is no turn of the conversation.
                answered.accept("error: no turn of this conversation is running, so the call was not run");
                return;
            }
            String id = "chat-ui-call-" + (++seq);
            parked.put(id, answered);
            StreamEvent call = StreamEvent.parkedCall(id, tool, argumentsJson);
            turnPump.tell(p -> p.offer(call));
        }

        /** The output of {@code closed} has closed: a prompt still waiting for its result is told, with the exit code. */
        void outputClosed(Process closed, Integer exitCode) {
            // Only for the process this reader reads: a process cancelled earlier must not end a later prompt.
            if (process != closed || !turnActive) return;
            StreamEvent event = StreamEvent.text(OUTPUT_CLOSED, exitCode == null ? null : String.valueOf(exitCode));
            turnPump.tell(p -> p.offer(event));
        }

        /** Gives every parked call {@link #TURN_ENDED}. */
        void answerAllParked() {
            List<java.util.function.Consumer<String>> waiting = List.copyOf(parked.values());
            parked.clear();
            for (java.util.function.Consumer<String> answered : waiting) answered.accept(TURN_ENDED);
        }

        /** Forgets the prompt's turn. */
        void forgetTurn() {
            turnActive = false;
            autonomousTurnOpen = false;
            turnPump.tell(TurnPump::forget);
            autonomousPump.tell(TurnPump::forget);
        }

        /**
         * Destroys the running process and resets all I/O handles. The process goes first, and with it the stdin: a prompt
         * that has not written yet then fails at once, and one that has is ended by the interrupt of its pump, which a later
         * start of a turn cannot take back.
         */
        void cancelNow() {
            cancels++;
            Process p = process;
            process = null;
            stdin = null;
            BlockingJob<Void> reader = readerJob;
            readerJob = null;
            if (reader != null) reader.cancel();
            suspended = false;
            // Ends the turn and the drain that are reading events, as the interrupt of their thread did.
            turnPump.tell(TurnPump::interrupt);
            autonomousPump.tell(TurnPump::interrupt);
            answerAllParked();
            forgetTurn();
            ending = 0;
            DeferredPrompt deferred = afterEnding;
            afterEnding = null;
            if (deferred != null) turnPump.tell(pump -> deferred.listener().onEnd(-1, null));
            if (p != null && p.isAlive()) {
                p.destroy();
                logger.info(binary + " CLI process cancelled");
            }
        }

        /**
         * The ending of turn {@code number} is over: its result came, its output closed, or its time ran out. A CLI still in
         * the turn is stopped, its session kept for the next prompt to resume; a prompt sent meanwhile starts now.
         */
        void endingOver(long number) {
            if (ending != number || number == 0) return;
            ending = 0;
            // Taken before a stop of the CLI, which ends a prompt still waiting as cancelled: this one is not cancelled.
            DeferredPrompt deferred = afterEnding;
            afterEnding = null;
            if (turnActive) {
                logger.warning(binary + " CLI did not end its interrupted turn in " + endingWaitMs + " ms; stopping it");
                cancelNow();
            } else {
                // The interrupted turn's last events, its result included, belong to no prompt.
                turnPump.tell(TurnPump::forget);
            }
            answerAllParked();
            if (deferred != null) {
                // Starting a process and writing to it block; that is a job's work, not this owner's.
                deferredStart = BlockingJob.start("cli-deferred-prompt", () -> {
                    startTurn(deferred.prompt(), deferred.imageDataUrls(), deferred.listener());
                    return null;
                }, null);
            }
        }
    }

    /** A prompt sent while an interrupted turn was being ended. */
    private record DeferredPrompt(String prompt, List<String> imageDataUrls, TurnListener listener) { }

    private final StateOwner<TurnPump> turnPump;
    private final StateOwner<TurnPump> autonomousPump;
    private final StateOwner<CliState> state;

    /** For a test: run when a start has counted the cancels so far, so a cancel sent after it is one that came during the start. */
    Runnable startBegan;

    private Process currentProcess() {
        return state.ask(s -> s.process);
    }

    private OutputStream stdin() throws IOException {
        OutputStream out = state.ask(s -> s.stdin);
        if (out == null) throw new IOException("No active process stdin");
        return out;
    }

    /** {@code --mcp-config}'s value, or {@code null} for none. Set and read inside the provider's own messages. */
    private String mcpConfigJson;
    /** {@code --append-system-prompt}'s value, or {@code null} for none. */
    private String appendSystemPrompt;
    private String apiKey;

    /**
     * Creates a new CLI process manager.
     *
     * @param binary       the CLI binary name (e.g. "claude", "codex")
     * @param apiKeyEnvVar the environment variable name used to pass the API key to the process
     * @param config       the initial configuration for the subprocess
     */
    public CliProcess(String binary, String apiKeyEnvVar, CliConfig config) {
        this(binary, apiKeyEnvVar, config, Delays.SCHEDULED);
    }

    /** As the public constructor, with the timers armed by {@code delays}: a test fires them itself. */
    CliProcess(String binary, String apiKeyEnvVar, CliConfig config, Delays delays) {
        this.binary = binary;
        this.apiKeyEnvVar = apiKeyEnvVar;
        this.delays = delays;
        this.turnPump = TurnPump.create("cli-turn", PARK_SETTLE_MS, IDLE_CHECK_MS, delays);
        this.autonomousPump = TurnPump.create("cli-autonomous", PARK_SETTLE_MS, AUTONOMOUS_QUIET_MS, delays);
        CliState initial = new CliState();
        initial.config = config;
        this.state = new StateOwner<>("cli-process", initial);
    }

    /**
     * Returns the current configuration.
     *
     * @return the active {@link CliConfig}
     */
    public CliConfig getConfig() { return state.ask(s -> s.config); }

    /**
     * Replaces the current configuration. Takes effect on the next process start.
     *
     * @param config the new configuration
     */
    public void setConfig(CliConfig config) { state.run(s -> s.config = config); }

    /**
     * Changes the options as one step of the owner: a setter on any thread and the turn's own update of the session id
     * cannot overwrite each other.
     */
    public void updateConfig(java.util.function.UnaryOperator<CliConfig> change) { state.run(s -> s.config = change.apply(s.config)); }

    /**
     * Sets the API key to be passed to the subprocess via its environment variable.
     *
     * @param key the API key value
     */
    public void setApiKey(String key) { this.apiKey = key; }

    /**
     * Returns the session ID from the most recent result event, or {@code null} if none.
     *
     * @return the last known session ID
     */
    public String getLastSessionId() { return state.ask(s -> s.lastSessionId); }

    /**
     * Clears the last known session ID. Called on /clear so the UI shows no session
     * until the next prompt establishes a new one.
     */
    public void clearLastSessionId() { state.run(s -> s.lastSessionId = null); }

    /**
     * Checks whether the underlying OS process is still running.
     *
     * @return {@code true} if the process is alive
     */
    public boolean isAlive() {
        Process p = currentProcess();
        return p != null && p.isAlive();
    }

    private boolean startProcess(long cancelsAtStart) throws IOException {
        String launchedModel = getConfig().model();
        List<String> cmd = buildCommand();
        logger.fine(() -> "Starting CLI: " + String.join(" ", cmd));

        Process started = launch(cmd).processBuilder().start();
        // The process is the owner's from now on. A cancel that came while it was being started is not lost: the owner
        // counts cancels, sees one since this start began, and the process is stopped here instead of being kept.
        boolean kept = state.ask(s -> {
            if (s.cancels != cancelsAtStart) return false;
            s.process = started;
            s.stdin = started.getOutputStream();
            s.launchedModel = launchedModel;
            return true;
        });
        if (!kept) {
            started.destroy();
            logger.info(binary + " CLI process cancelled while it started");
            return false;
        }
        BufferedReader stdoutReader =
                new BufferedReader(new InputStreamReader(started.getInputStream()));

        // A job reads stdout for the life of the process and tells the owner each parsed event, which routes it to the
        // turn or to the autonomous turns: both prompted and autonomous (background-job / ScheduleWakeup) turns.
        BlockingJob<Void> stdoutJob = BlockingJob.start("cli-stdout", () -> {
            try {
                String line;
                while ((line = stdoutReader.readLine()) != null) {
                    line = stripAnsi(line).trim();
                    if (line.isEmpty() || !line.startsWith("{")) continue;
                    String logLine = line;
                    logger.info(() -> "stdout: " + logLine);
                    for (StreamEvent event : parser.parse(line)) {
                        // Kept from the init event too, not only from a turn's result: a turn that is
                        // interrupted before its result would otherwise leave no session to resume, and
                        // the next prompt would start a new session without the interrupted steps
                        // (TimekeeperPausesATurnForAnUrgentRequest_261107_oo01).
                        if (("result".equals(event.type()) || "system".equals(event.type()))
                                && event.sessionId() != null) {
                            String sessionId = event.sessionId();
                            state.tell(s -> s.lastSessionId = sessionId);
                        }
                        routeEvent(event);
                    }
                }
            } catch (IOException ignored) {}
            // The output closed: the process is ending. A prompt still waiting for its result is told at once, with how
            // the process ended (TurnWithoutAnAnswerTellsTheAsker_261119_oo01).
            Integer exitCode = null;
            try {
                started.onExit().get(5, TimeUnit.SECONDS);
                exitCode = started.exitValue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException e) {
                // The process did not end in time: the exit code stays unknown.
            }
            Integer code = exitCode;
            state.tell(s -> s.outputClosed(started, code));
            return null;
        }, started::destroy);
        state.run(s -> s.readerJob = stdoutJob);

        // stderr is only logged; its job ends with the process and nobody waits for it.
        Process proc = started;
        BlockingJob.start("cli-stderr", () -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getErrorStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String msg = line;
                    logger.fine(() -> "stderr: " + msg);
                }
            } catch (IOException ignored) {}
            return null;
        }, proc::destroy);
        return true;
    }

    /**
     * Sends a prompt and returns at once; the turn's events and its end reach {@code listener}. The process stays alive
     * after a turn completes.
     *
     * <p>Writes the user message to stdin and attaches the listener to the turn's pump, which hands it the events the
     * output reader routes to the turn until a {@code result} event, or until the CLI is parked on calls.</p>
     */
    public void sendPrompt(String prompt, TurnListener listener) {
        sendPrompt(prompt, List.of(), listener);
    }

    /**
     * Sends a prompt with attached images. See {@link #sendPrompt(String, TurnListener)} for the turn protocol;
     * {@code imageDataUrls} are data URLs (e.g. {@code data:image/png;base64,...}) rendered as Claude image content
     * blocks alongside the text.
     *
     * <p>A prompt sent while an interrupted turn is being ended ({@link #endTurn}) starts when that ending is over.</p>
     */
    public void sendPrompt(String prompt, List<String> imageDataUrls, TurnListener listener) {
        boolean deferred = state.ask(s -> {
            if (s.ending == 0) return false;
            s.afterEnding = new DeferredPrompt(prompt, imageDataUrls, listener);
            return true;
        });
        if (!deferred) startTurn(prompt, imageDataUrls, listener);
    }

    private void startTurn(String prompt, List<String> imageDataUrls, TurnListener listener) {
        // A model or window chosen since the process started reaches it only by starting it again (--model and the 1M switch
        // are read at start), so between turns the process is stopped here and started below, resuming the session.
        boolean changed = state.ask(s -> s.process != null && s.process.isAlive() && !s.suspended && !s.turnActive
                && ClaudeModelChoice.needsRestart(s.launchedModel, s.config.model()));
        if (changed) restartBeforeNextPrompt();
        long cancelsAtTurn;
        try {
            Process running = currentProcess();
            if (running == null || !running.isAlive()) {
                long cancelsAtStart = state.ask(s -> s.cancels);
                if (startBegan != null) startBegan.run();
                state.run(s -> {
                    s.autonomousTurnOpen = false;
                    turnPump.tell(TurnPump::forget);
                    autonomousPump.tell(TurnPump::forget);
                });
                if (!startProcess(cancelsAtStart)) {
                    listener.onEnd(-1, null);
                    return;
                }
            }
            // Mark the turn active before writing so the reader routes the response to the turn.
            cancelsAtTurn = beginTurn();
            writeUserMessage(prompt, imageDataUrls);
        } catch (IOException e) {
            listener.onEnd(-1, e);
            return;
        }
        PromptTurn turn = new PromptTurn(listener);
        // A cancel that came since the turn began has interrupted no party yet; the turn ends as interrupted instead.
        state.tell(s -> {
            if (s.cancels != cancelsAtTurn) turnPump.tell(p -> listener.onEnd(-1, null));
            else turnPump.tell(p -> p.attach(turn));
        });
    }

    /**
     * The listener was told this: the CLI is parked on calls to chat-ui's tools, which the listener was given as
     * {@link StreamEvent#parkedCall} events. Its turn goes on after {@link #answer} and {@link #resume}.
     */
    public static final int SUSPENDED = 1;

    /** How long Claude Code waits for one call to chat-ui's tools: a day, as long as any step of a turn. */
    static final long MCP_TOOL_TIMEOUT_MS = 24L * 60 * 60 * 1000;

    /** Claude Code's variable for the prompt cache lifetime of the main conversation: {@code 5m} or {@code 1h}. */
    static final String PROMPT_CACHE_TTL_ENV = "CLAUDE_CODE_PROMPT_CACHE_TTL";

    /** How long, after one parked call, the calls the CLI makes alongside it are waited for. */
    static final long PARK_SETTLE_MS = 300;

    /** What a call still parked when the conversation's turn ends receives as its result. */
    static final String TURN_ENDED = "error: this conversation's turn has ended before the call ran (it asked the "
            + "person, reached its step limit, or was paused for an urgent request). Do not go on; the conversation "
            + "sends a new message when the work continues.";

    /**
     * Goes on with the turn after the listener was told {@link #SUSPENDED} and the parked calls were answered; returns at
     * once, and the turn's events from where it stopped reach {@code listener}, until its result or the next parked call.
     *
     * @throws IllegalStateException when no turn of the CLI is parked
     */
    public void resume(TurnListener listener) {
        PromptTurn turn = new PromptTurn(listener);
        boolean resumed = state.ask(s -> {
            if (!s.suspended) return false;
            s.suspended = false;
            turnPump.tell(p -> p.attach(turn));
            return true;
        });
        if (!resumed) throw new IllegalStateException("no turn of the CLI is parked");
    }

    /** @return whether the CLI's turn is parked on calls to chat-ui's tools ({@link #SUSPENDED}) */
    public boolean isSuspended() { return state.ask(s -> s.suspended); }

    /**
     * Parks a call the CLI made to a tool of chat-ui's MCP server, from the thread that took the MCP request. The
     * running turn reports it as a {@link StreamEvent#parkedCall} event; {@code answered} is run once with what
     * {@link #answer} gives, or with {@link #TURN_ENDED} when {@link #endTurn} comes first.
     *
     * @param tool          the tool's name
     * @param argumentsJson the arguments as a JSON object text
     * @param answered      what the party that waits does with the observation the CLI receives (it tells its actor)
     */
    public void park(String tool, String argumentsJson, java.util.function.Consumer<String> answered) {
        state.run(s -> s.park(tool, argumentsJson, answered));
    }

    /**
     * Gives a parked call its result; the CLI receives it as the MCP response.
     *
     * @param callId the id of the {@link StreamEvent#parkedCall} event
     * @param text   the observation
     */
    public void answer(String callId, String text) {
        java.util.function.Consumer<String> waiter = state.ask(s -> s.parked.remove(callId));
        if (waiter != null) waiter.accept(text);
    }

    /**
     * The conversation's turn has ended; returns without waiting for the CLI. Calls still parked receive
     * {@link #TURN_ENDED}; a CLI turn not yet at its result is interrupted and its events up to the result dropped, calls it
     * parks meanwhile answered with {@link #TURN_ENDED}. A CLI that does not reach its result within {@code waitMs} is
     * stopped; its session is kept, and the next prompt resumes it. A prompt sent before the ending is over starts when it
     * is.
     *
     * @param waitMs how long to wait for the interrupted turn's result
     */
    public void endTurn(long waitMs) {
        long number = state.ask(s -> {
            s.suspended = false;
            if (!s.turnActive) return 0L;
            s.ending = ++s.endings;
            s.endingWaitMs = waitMs;
            return s.ending;
        });
        if (number != 0 && isAlive()) {
            try {
                writeInterrupt();
            } catch (IOException e) {
                logger.log(Level.WARNING, binary + " CLI: could not send the interrupt", e);
            }
        }
        answerAllParked();
        if (number == 0) {
            // The interrupted turn's last events, its result included, belong to no prompt.
            state.run(s -> {
                turnPump.tell(TurnPump::forget);
                s.answerAllParked();
            });
            return;
        }
        turnPump.tell(p -> p.attach(new EndingTurn(number)));
        delays.after(state, waitMs, s -> s.endingOver(number));
    }

    private void answerAllParked() {
        state.run(CliState::answerAllParked);
    }

    /** Writes Claude Code's stream-json interrupt, which ends the running turn with a result. */
    void writeInterrupt() throws IOException {
        OutputStream stdinStream = stdin();
        String json = "{\"type\":\"control_request\",\"request_id\":\"interrupt-" + state.ask(s -> ++s.seq)
                + "\",\"request\":{\"subtype\":\"interrupt\"}}\n";
        stdinStream.write(json.getBytes(StandardCharsets.UTF_8));
        stdinStream.flush();
    }

    /** A prompt's turn, attached to the turn's pump: its events go to the listener until its result or a parked step. */
    private final class PromptTurn implements TurnPump.Party {
        private final TurnListener listener;
        private boolean closed;
        private Integer exitCode;

        PromptTurn(TurnListener listener) {
            this.listener = listener;
        }

        @Override
        public TurnPump.Step event(StreamEvent event) {
            if (OUTPUT_CLOSED.equals(event.type())) {
                closed = true;
                exitCode = event.content() == null ? null : Integer.valueOf(event.content());
                return TurnPump.Step.LAST;
            }
            listener.onEvent(event);
            return "result".equals(event.type()) ? TurnPump.Step.LAST : TurnPump.Step.GO_ON;
        }

        @Override
        public boolean idle() {
            Process alive = currentProcess();
            if (alive != null && alive.isAlive()) {
                // Process is alive but slow (e.g. 529 retries in progress) — keep waiting.
                // Do NOT end here: the response will eventually arrive and must reach the listener.
                logger.info(binary + " CLI: no event in 60s but process is alive — continuing to wait...");
                return false;
            }
            exitCode = alive == null ? null : alive.exitValue();
            closed = true;
            return true;
        }

        @Override
        public void ended(TurnPump.End how) {
            switch (how) {
                case LAST, IDLE -> {
                    if (closed) listener.onEnd(-1, endedWithoutResult(exitCode));
                    else listener.onEnd(0, null);
                }
                case SETTLED -> {
                    state.run(s -> s.suspended = true);
                    listener.onEnd(SUSPENDED, null);
                }
                case INTERRUPTED -> listener.onEnd(-1, null);
            }
        }
    }

    /**
     * The turn {@link #endTurn} interrupted, attached to the turn's pump until its result: calls the CLI parks meanwhile
     * are answered with {@link #TURN_ENDED}, and nothing reaches a prompt.
     */
    private final class EndingTurn implements TurnPump.Party {
        private final long number;

        EndingTurn(long number) {
            this.number = number;
        }

        @Override
        public TurnPump.Step event(StreamEvent event) {
            if (StreamEvent.PARKED_CALL.equals(event.type())) {
                answer(event.toolUseId(), TURN_ENDED);
                return TurnPump.Step.GO_ON;
            }
            return "result".equals(event.type()) || OUTPUT_CLOSED.equals(event.type())
                    ? TurnPump.Step.LAST : TurnPump.Step.GO_ON;
        }

        @Override
        public boolean settles() { return false; }

        @Override
        public void ended(TurnPump.End how) {
            state.tell(s -> s.endingOver(number));
        }
    }

    /** An autonomous turn's drain, attached to the autonomous pump until the turn's result or until it goes quiet. */
    private static final class AutonomousDrain implements TurnPump.Party {
        private final AutonomousListener listener;
        private boolean surfaced;

        AutonomousDrain(AutonomousListener listener) {
            this.listener = listener;
        }

        @Override
        public TurnPump.Step event(StreamEvent event) {
            listener.onEvent(event);
            surfaced = true;
            return "result".equals(event.type()) ? TurnPump.Step.LAST : TurnPump.Step.GO_ON;
        }

        @Override
        public boolean settles() { return false; }

        @Override
        public boolean idle() { return true; }

        @Override
        public void ended(TurnPump.End how) {
            listener.onEnd(surfaced);
        }
    }

    /** The type of the event the output reader leaves for a waiting prompt when the process's output closes. */
    static final String OUTPUT_CLOSED = "output_closed";

    /**
     * The process ended in the middle of a prompt, before it wrote the prompt's {@code result}. Whatever it was
     * doing for the prompt did not finish; the caller treats the prompt as failed
     * ({@code TurnWithoutAnAnswerTellsTheAsker_261119_oo01}).
     */
    public static final class EndedWithoutResult extends IOException {
        private final Integer exitCode;

        EndedWithoutResult(String binary, Integer exitCode) {
            super("the " + Path.of(binary).getFileName() + " CLI process ended without a result ("
                    + (exitCode == null ? "exit code unknown" : "exit code " + exitCode) + ")");
            this.exitCode = exitCode;
        }

        /** @return the process's exit code, or {@code null} when it had not exited within a few seconds */
        public Integer exitCode() { return exitCode; }
    }

    /** Forgets the prompt's turn and says how the process ended. */
    private EndedWithoutResult endedWithoutResult(Integer code) {
        state.run(CliState::forgetTurn);
        logger.warning(binary + " CLI ended in the middle of a prompt, exit code " + code);
        return new EndedWithoutResult(binary, code);
    }

    /**
     * Drains one autonomous turn (output produced while no prompt's turn was active — e.g. a background job finishing or a
     * ScheduleWakeup firing) and returns at once: its events reach {@code listener} until the turn's result, or until none
     * has come for {@link #AUTONOMOUS_QUIET_MS}. With nothing buffered the listener is told at once that nothing surfaced.
     */
    public void drainAutonomous(AutonomousListener listener) {
        autonomousPump.tell(p -> {
            if (!p.hasBuffered()) {
                listener.onEnd(false);
                return;
            }
            p.attach(new AutonomousDrain(listener));
        });
    }

    /**
     * Returns whether any autonomous event is currently buffered. Non-blocking; safe to call
     * from any thread. The idle monitor uses this cheap check before committing to a drain.
     *
     * @return {@code true} if at least one autonomous event is waiting
     */
    public boolean hasAutonomousEvent() {
        return autonomousPump.ask(TurnPump::hasBuffered);
    }

    /**
     * Marks a prompt turn as started so subsequent events route to the turn.
     *
     * @return the cancels counted so far, so a cancel that comes after it can be told apart
     */
    long beginTurn() {
        return state.ask(s -> {
            s.turnActive = true;
            return s.cancels;
        });
    }

    /** For a test: attaches {@code listener} to the turn {@link #beginTurn} began, as {@link #sendPrompt} does after writing. */
    void listenToTurn(TurnListener listener) {
        PromptTurn turn = new PromptTurn(listener);
        turnPump.tell(p -> p.attach(turn));
    }

    /** Returns whether a prompt turn is currently in flight (visible for testing). */
    boolean isTurnActive() { return state.ask(s -> s.turnActive); }

    /**
     * Routes one parsed event to the turn or to the autonomous turns depending on whether a prompt turn is in flight. The
     * {@code result} event is the turn boundary: it belongs to the active turn, and everything after it (until the next
     * prompt) is autonomous. Flipping {@code turnActive} in the owner, in the order the reader told the events, closes the
     * window in which a post-result event could leak into the turn and be mis-delivered as the next prompt's response.
     *
     * @param event the parsed stream event to route
     */
    void routeEvent(StreamEvent event) {
        state.tell(s -> s.route(event));
    }

    /** For a test: the job that started the latest prompt deferred by {@link #endTurn}, or {@code null}. */
    BlockingJob<Void> deferredStart() {
        return state.ask(s -> s.deferredStart);
    }

    /** For a test: the job that reads the running process's stdout, or {@code null}. */
    BlockingJob<Void> readerJob() {
        return state.ask(s -> s.readerJob);
    }

    /**
     * For a test: returns when what was sent so far has been handled. A message to the state tells the pumps, and a party
     * of a pump may tell the state again, so the owners are passed in that order twice.
     */
    void sync() {
        for (int pass = 0; pass < 2; pass++) {
            state.run(s -> { });
            turnPump.run(p -> { });
            autonomousPump.run(p -> { });
        }
    }

    /**
     * Destroys the running CLI process and resets all I/O handles. A turn or drain that is reading events ends as
     * interrupted, and the calls parked on it receive {@link #TURN_ENDED}.
     */
    public void cancel() {
        state.run(CliState::cancelNow);
    }

    /**
     * Writes a user message to the process stdin in stream-json format.
     *
     * @param text the message text to send
     * @throws IOException if the process stdin is not available or writing fails
     */
    public void writeUserMessage(String text) throws IOException {
        writeUserMessage(text, List.of());
    }

    /**
     * Writes a user message with attached images to the process stdin in stream-json format.
     *
     * @param text          the message text to send
     * @param imageDataUrls data URLs (e.g. {@code data:image/png;base64,...}); when empty, the
     *                      content is sent as a plain string, identical to {@link #writeUserMessage(String)}
     * @throws IOException if the process stdin is not available or writing fails
     */
    public void writeUserMessage(String text, List<String> imageDataUrls) throws IOException {
        OutputStream stdinStream = stdin();
        String json = "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":"
            + buildContentJson(text, imageDataUrls) + "}}\n";
        stdinStream.write(json.getBytes(StandardCharsets.UTF_8));
        stdinStream.flush();
    }

    static String buildContentJson(String text, List<String> imageDataUrls) {
        if (imageDataUrls == null || imageDataUrls.isEmpty()) {
            return escapeJsonString(text);
        }
        StringBuilder sb = new StringBuilder("[{\"type\":\"text\",\"text\":")
            .append(escapeJsonString(text)).append("}");
        for (String dataUrl : imageDataUrls) {
            sb.append(",{\"type\":\"image\",\"source\":{\"type\":\"base64\",\"media_type\":")
              .append(escapeJsonString(mediaTypeOf(dataUrl)))
              .append(",\"data\":")
              .append(escapeJsonString(base64DataOf(dataUrl)))
              .append("}}");
        }
        return sb.append("]").toString();
    }

    private static String mediaTypeOf(String dataUrl) {
        int colon = dataUrl.indexOf(':');
        int semicolon = dataUrl.indexOf(';');
        if (colon < 0 || semicolon < 0 || semicolon < colon) return "image/png";
        return dataUrl.substring(colon + 1, semicolon);
    }

    private static String base64DataOf(String dataUrl) {
        int comma = dataUrl.indexOf(',');
        return comma < 0 ? dataUrl : dataUrl.substring(comma + 1);
    }

    /**
     * Sends a permission response back to the CLI process.
     *
     * <p>Claude Code CLI expects permission responses as a tool result in stream-json format.
     * The {@code response} should be one of: "yes", "yes-dont-ask-again", "no".</p>
     *
     * @param toolUseId the tool_use_id from the permission request
     * @param response  the user's answer ("yes", "yes-dont-ask-again", or "no")
     * @throws IOException if writing to the process stdin fails
     */
    public void writePermissionResponse(String toolUseId, String response) throws IOException {
        OutputStream stdinStream = stdin();
        String normalised = normalisePermissionResponse(response);
        String json = "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":"
            + "[{\"type\":\"tool_result\",\"tool_use_id\":"
            + escapeJsonString(toolUseId) + ",\"content\":"
            + escapeJsonString(normalised) + "}]}}\n";
        stdinStream.write(json.getBytes(StandardCharsets.UTF_8));
        stdinStream.flush();
        logger.info("Permission response sent: " + normalised + " for tool_use_id=" + toolUseId);
    }

    static String normalisePermissionResponse(String raw) {
        if (raw == null) return "no";
        return switch (raw.toLowerCase().trim()) {
            case "yes", "y", "1", "ok", "allow" -> "yes";
            case "yes-dont-ask-again", "yes, don't ask again",
                 "yes don't ask again", "always" -> "yes-dont-ask-again";
            default -> "no";
        };
    }

    /**
     * @param cmd the command line {@link #buildCommand()} made
     * @return how the CLI process is started: Claude Code's own nesting variables removed, the API key under its
     *         variable when one is set, and the configured working directory
     */
    HarnessLaunch launch(List<String> cmd) {
        java.util.Map<String, String> added = new java.util.HashMap<>();
        if (apiKey != null && !apiKey.isBlank()) added.put(apiKeyEnvVar, apiKey);
        // A call to chat-ui's tools waits while the conversation runs it as a step of its own; Claude Code must not
        // give up on it first (https://code.claude.com/docs/en/mcp, MCP_TOOL_TIMEOUT).
        if (mcpConfigJson != null) added.put("MCP_TOOL_TIMEOUT", String.valueOf(MCP_TOOL_TIMEOUT_MS));
        // Without this, a Claude Code process whose account is using extra usage writes every request after its first with a
        // 5-minute cache lifetime, so a conversation that waits longer than that between turns re-creates its whole context.
        // The variable takes precedence over that rule in the CLI.
        added.put(PROMPT_CACHE_TTL_ENV, "1h");
        CliConfig config = getConfig();
        // The conversation's window choice, as the process's own environment: 200K sets the CLI's switch for this process
        // only; any other choice removes it, so a variable this program inherited cannot decide a conversation's window.
        List<String> removed = new java.util.ArrayList<>(List.of("CLAUDECODE", "CLAUDE_CODE_ENTRYPOINT"));
        if (ClaudeModelChoice.parse(config.model()).standardWindow()) added.put(ClaudeModelChoice.DISABLE_1M_ENV, "1");
        else removed.add(ClaudeModelChoice.DISABLE_1M_ENV);
        return new HarnessLaunch(cmd, removed, added,
                config.workingDir() == null ? null : java.nio.file.Path.of(config.workingDir()));
    }

    /**
     * Hands the CLI agent-connector-kernel's MCP server from the next start of the process on (tasks/todo.md,
     * Decisions 5). chat-ui never calls this: its conversations keep the {@code <invoke>} path (Decisions 3).
     *
     * @param entry the server, or {@code null} for none
     */
    public void setMcpEntry(HarnessLaunch.McpEntry entry) { this.mcpConfigJson = entry == null ? null : entry.claudeMcpConfig(); }

    /**
     * Hands the CLI an MCP configuration from the next start of the process on.
     *
     * @param json {@code --mcp-config}'s value, or {@code null} for none
     */
    public void setMcpConfig(String json) { this.mcpConfigJson = json; }

    /**
     * Sets {@code --append-system-prompt} for the next start of the process.
     *
     * @param text the text, or {@code null} for none
     * @return whether it differs from the text set before, so a running process must be started again to see it
     */
    public boolean setAppendSystemPrompt(String text) {
        boolean changed = !java.util.Objects.equals(text, appendSystemPrompt);
        this.appendSystemPrompt = text;
        return changed;
    }

    /**
     * Stops the process between turns, keeping its session, so the next prompt starts it again with the current
     * options and {@code --resume}.
     */
    public void restartBeforeNextPrompt() {
        if (currentProcess() == null) return;
        String lastSessionId = getLastSessionId();
        if (lastSessionId != null) updateConfig(c -> c.withSessionId(lastSessionId));
        cancel();
    }

    List<String> buildCommand() {
        CliConfig config = getConfig();   // one set of options for the whole command
        List<String> cmd = new ArrayList<>();
        // The CLI writes to a pipe here, not a TTY, so libc switches its stdout from line
        // buffering to 4KB block buffering. Events then sit in the buffer instead of reaching
        // us as they are produced, and the whole turn arrives at once when the process flushes.
        // stdbuf -oL forces line buffering so each JSON event is delivered as it is written.
        cmd.add("stdbuf");
        cmd.add("-oL");
        cmd.add(binary);
        cmd.add("--output-format");
        cmd.add("stream-json");
        cmd.add("--input-format");
        cmd.add("stream-json");
        cmd.add("--verbose");

        // The window choice ("sonnet[200k]") is chat-ui's own and is not a model name: --model gets the model only.
        String cliModel = ClaudeModelChoice.parse(config.model()).cliModel();
        if (cliModel != null) { cmd.add("--model"); cmd.add(cliModel); }
        // Left off entirely when unset, so the CLI applies its own default effort rather than
        // this program picking one and freezing it as the CLI's default changes.
        if (config.effort() != null && !config.effort().isBlank()) {
            cmd.add("--effort"); cmd.add(config.effort());
        }
        if (config.systemPrompt() != null) { cmd.add("--system-prompt"); cmd.add(config.systemPrompt()); }
        if (config.maxTurns() > 0) { cmd.add("--max-turns"); cmd.add(String.valueOf(config.maxTurns())); }
        if (config.sessionId() != null) { cmd.add("--resume"); cmd.add(config.sessionId()); }
        if (config.continueSession()) cmd.add("-c");
        if (config.permissionMode() != null && !config.permissionMode().isBlank()) {
            cmd.add("--permission-mode");
            cmd.add(config.permissionMode());
        }
        if (config.allowedTools() != null) {
            for (String tool : config.allowedTools()) { cmd.add("--allowedTools"); cmd.add(tool); }
        }
        // "" is a real value here: it disables every built-in tool, which is how a conversation
        // uses Claude as a bare model and runs this program's own tools instead
        // (CliHarnessProvider_260912_oo01).
        if (config.tools() != null) { cmd.add("--tools"); cmd.add(config.tools()); }
        if (appendSystemPrompt != null && !appendSystemPrompt.isBlank()) {
            cmd.add("--append-system-prompt");
            cmd.add(appendSystemPrompt);
        }
        if (mcpConfigJson != null) { cmd.add("--mcp-config"); cmd.add(mcpConfigJson); }
        return cmd;
    }

    static String stripAnsi(String s) {
        return ANSI_PATTERN.matcher(s).replaceAll("");
    }

    static String escapeJsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append("\"");
        return sb.toString();
    }

}
