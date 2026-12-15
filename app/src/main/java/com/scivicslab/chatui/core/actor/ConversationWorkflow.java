package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the rows a person lined up in a conversation's right-pane Workflow
 * ({@code ConversationWorkflowPanel_261215_oo01}, {@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}).
 *
 * <p>Each row is a state whose step runs one or more actions of {@code chats} in order: {@code send} puts a prompt
 * into the conversation's own prompt queue, the same way {@code ask_chat} does, and waits for the reply of that turn;
 * {@code sendTo} does the same with one of its workers; {@code addWorker} and {@code removeWorker} make and delete a
 * worker. A row whose actions all succeed goes to the row it names (the next one by default); when one fails, by an
 * error or by no reply in time, the rest are not run and the run goes to the next row.</p>
 *
 * <p>The workflow runs on a {@link PlanRunner} that is a child of the conversation's own actor,
 * named {@code <conversation>.workflow}; it is made at the first run and reused after that. One
 * conversation runs one list at a time.</p>
 *
 * <p>A plain POJO meant to live in one actor: every method is called on that actor's thread. The
 * runner reports each step and the end of the run back to this actor with {@code tell}, so the
 * current state is only ever touched here, and a run's {@link #start future} completes after its last
 * move has been recorded.</p>
 */
public final class ConversationWorkflow {

    private static final Logger LOG = Logger.getLogger(ConversationWorkflow.class.getName());

    /** The current state once the run has reached the end. */
    public static final String END = "end";

    /**
     * What a run looks like at one moment.
     *
     * @param running whether it has not ended yet
     * @param current the state the run is in: the number of the row (from 1) whose step runs from it, or
     *                {@link #END}. A run that stopped before the end stays where it stopped.
     * @param outcome how it ended, empty while it runs
     */
    public record Snapshot(boolean running, String current, String outcome) { }

    /** What the runner's name adds to the conversation's name. */
    public static final String RUNNER_SUFFIX = ".workflow";

    /** The step listener's line for a transition taken, e.g. {@code step 0 row-1 [0 -> 1] ok}: the group is the to-state. */
    private static final Pattern TAKEN = Pattern.compile("^step \\d+ \\S+ \\[\\S+ -> (\\S+)\\] ok");

    private final IIActorSystem system;
    /** This object's own actor, which the runners report back to. */
    private ActorRef<ConversationWorkflow> self;
    /** The latest run of each conversation, by the conversation's full name. */
    private final Map<String, Run> runs = new HashMap<>();

    /** @param system where the conversations, {@code chats} and the runners are */
    public ConversationWorkflow(IIActorSystem system) {
        this.system = system;
    }

    /** @param self the actor this object lives in */
    public void setSelf(ActorRef<ConversationWorkflow> self) {
        this.self = self;
    }

    /** @return the runner's actor name for {@code chat} */
    public static String runnerName(String chat) {
        return chat + RUNNER_SUFFIX;
    }

    /**
     * The workflow for {@code rows} ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}). Row {@code n} runs in
     * state {@code n-1} as two steps: its actions, going to the state of the row it names on success, and then
     * {@code carryOn}, going to state {@code n}, which the engine takes when an action failed. State {@code N} (the end
     * of {@code N} rows) goes to {@code end} with {@code finish}.
     *
     * @param chat   the conversation's full name: where {@code send} goes, and whose workers the others touch
     * @param waiter who waits for each reply: the runner's own name
     * @param rows   the rows, already {@link WorkflowRow#check checked}
     * @return the workflow as YAML; every value is quoted by the dumper, so a prompt arrives as typed
     */
    public static String yaml(String chat, String waiter, List<WorkflowRow> rows) {
        java.util.Set<String> names = WorkflowRow.workerNames(rows);
        List<Map<String, Object>> steps = new ArrayList<>();
        int size = rows.size();
        for (int n = 1; n <= size; n++) {
            WorkflowRow row = rows.get(n - 1);
            String from = String.valueOf(n - 1);
            String to = String.valueOf(row.onSuccess(n, size) - 1);
            List<Map<String, Object>> actions = new ArrayList<>();
            for (WorkflowAction a : row.actions()) actions.addAll(actionsOf(a, chat, waiter, names));
            steps.add(step(from, to, "row-" + n, actions));
            steps.add(step(from, String.valueOf(n), "skip-" + n, List.of(own("carryOn"))));
        }
        steps.add(step(String.valueOf(size), "end", "finish", List.of(own("finish"))));

        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("name", "conversation-workflow");
        doc.put("steps", steps);
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setDefaultScalarStyle(DumperOptions.ScalarStyle.DOUBLE_QUOTED);
        options.setWidth(Integer.MAX_VALUE);
        return new Yaml(options).dump(doc);
    }

    /** The workflow actions of one row action; {@code addWorker} also keeps the new worker's full name under its name. */
    private static List<Map<String, Object>> actionsOf(WorkflowAction row, String chat, String waiter, java.util.Set<String> names) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("chat", chat);
        String method;
        switch (row.action()) {
            case WorkflowAction.SEND -> {
                method = "ask";
                args.put("prompt", row.prompt());
                args.put("waiter", waiter);
            }
            case WorkflowAction.SEND_TO -> {
                method = "askWorker";
                args.put("worker", workerArg(row.worker(), names));
                args.put("prompt", row.prompt());
                args.put("waiter", waiter);
            }
            case WorkflowAction.ADD_WORKER -> {
                method = "addWorker";
                args.put("provider", row.provider() == null ? "" : row.provider().strip());
                args.put("model", row.model() == null ? "" : row.model().strip());
            }
            case WorkflowAction.REMOVE_WORKER -> {
                method = "removeWorker";
                args.put("worker", workerArg(row.worker(), names));
            }
            default -> throw new IllegalArgumentException("unknown action " + row.action());
        }
        Map<String, Object> action = new LinkedHashMap<>();
        action.put("actor", "chats");
        action.put("method", method);
        action.put("arguments", args);
        if (!WorkflowAction.ADD_WORKER.equals(row.action())) return List.of(action);
        Map<String, Object> keep = new LinkedHashMap<>();
        keep.put("path", workerKey(row.worker().strip()));
        keep.put("value", "jexl:result");
        Map<String, Object> put = new LinkedHashMap<>();
        put.put("actor", "this");
        put.put("method", "putJson");
        put.put("arguments", keep);
        put.put("execution", "direct");
        return List.of(action, put);
    }

    /** A worker an {@code addWorker} row named is read from the runner's state; anything else is a conversation's id. */
    private static String workerArg(String worker, java.util.Set<String> names) {
        String w = worker.strip();
        return names.contains(w) ? "jexl:state.getString(\"" + workerKey(w) + "\")" : w;
    }

    /** @return where the runner's state keeps the full name of the worker an {@code addWorker} row named */
    static String workerKey(String name) {
        return "worker_" + name;
    }

    private static Map<String, Object> step(String from, String to, String label, List<Map<String, Object>> actions) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("states", List.of(from, to));
        step.put("label", label);
        step.put("actions", actions);
        return step;
    }

    /** An action on the runner itself; direct, because the run itself occupies the runner's mailbox. */
    private static Map<String, Object> own(String method) {
        Map<String, Object> action = new LinkedHashMap<>();
        action.put("actor", "this");
        action.put("method", method);
        action.put("arguments", List.of());
        action.put("execution", "direct");
        return action;
    }

    /**
     * Starts running {@code rows} in {@code chat}.
     *
     * @param chat the conversation's full name; its actor becomes the runner's parent
     * @param rows the rows, in order
     * @return completed with the run's outcome once the run has ended and its current state is final
     * @throws IllegalArgumentException naming the first row that cannot run
     * @throws IllegalStateException    when the conversation is still running an earlier list
     */
    public CompletableFuture<String> start(String chat, List<WorkflowRow> rows) {
        WorkflowRow.check(rows);
        Run previous = runs.get(chat);
        if (previous != null && previous.isRunning()) {
            throw new IllegalStateException("a workflow is already running in " + chat);
        }
        Run run = new Run(rows.size());
        runs.put(chat, run);
        PlanRunnerIIAR runnerRef = runnerOf(chat);
        go(self, runnerRef, run, yaml(chat, runnerRef.getName(), rows));
        return run.done;
    }

    /** @return the latest run in {@code chat} since start-up, if any */
    public Optional<Snapshot> snapshot(String chat) {
        Run run = runs.get(chat);
        if (run == null) return Optional.empty();
        return Optional.of(new Snapshot(run.isRunning(), run.current, run.isRunning() ? "" : run.done.getNow("")));
    }

    /** The conversation's runner, made under the conversation's actor at the first run. */
    private PlanRunnerIIAR runnerOf(String chat) {
        String name = runnerName(chat);
        IIActorRef<?> existing = system.getIIActor(name);
        if (existing instanceof PlanRunnerIIAR runner) return runner;

        PlanRunner runner = new PlanRunner(name, system);
        PlanRunnerIIAR runnerRef = new PlanRunnerIIAR(name, runner, system);
        runnerRef.setParentName(chat);
        ActorRef<?> parent = system.getActor(chat);
        if (parent == null) parent = system.getIIActor(chat);
        if (parent != null) parent.getNamesOfChildren().add(name);
        system.addIIActor(runnerRef);
        return runnerRef;
    }

    /**
     * Loads the workflow into the runner and runs it, as one message to the runner (as a project's
     * job does). Each step and the end are told back to {@code workflow}.
     */
    private static void go(ActorRef<ConversationWorkflow> workflow, PlanRunnerIIAR runnerRef, Run run, String yaml) {
        runnerRef.tell(interp -> {
            PlanRunner runner = (PlanRunner) interp;
            // The runner's own waiter; the run's future is completed by this actor in ended(), after the last status.
            runner.setDone(new CompletableFuture<>());
            runner.setStepListener(line -> workflow.tell(w -> w.stepped(run, line)));
            String outcome;
            try {
                runner.clearStop();
                runner.reset();
                runner.readYaml(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
                workflow.tell(w -> w.began(run));
                var result = runner.runUntilEnd();
                outcome = result.isSuccess()
                        ? (runner.lastResult() != null ? runner.lastResult() : "(workflow finished)")
                        : "(workflow did not finish: " + result.getResult() + ")";
            } catch (Throwable t) {
                LOG.log(Level.WARNING, "workflow " + runnerRef.getName() + " failed", t);
                outcome = "(workflow failed: " + t + ")";
            } finally {
                runner.setStepListener(null);
            }
            String ended = outcome;
            workflow.tell(w -> w.ended(run, ended));
        });
    }

    void began(Run run) {
        if (run.isRunning() && run.current.isEmpty()) run.current = "1";
    }

    /** Follows one line of the runner's step listener: a transition taken moves the current state to its to-state. */
    void stepped(Run run, String line) {
        Matcher m = TAKEN.matcher(line);
        if (m.find()) run.current = run.rowOf(m.group(1));
    }

    /** Ends the run; the current state stays where the run was. */
    void ended(Run run, String outcome) {
        run.done.complete(outcome);
    }

    /** One run of a list of rows; touched only on the owning actor's thread. */
    static final class Run {
        final int size;
        /** The current state as {@link Snapshot#current}; empty until the run has begun. */
        String current = "";
        final CompletableFuture<String> done = new CompletableFuture<>();

        Run(int size) {
            this.size = size;
        }

        /** State {@code k} is row {@code k+1}'s; state {@code size}, past the last row, only leads to the end. */
        String rowOf(String state) {
            if (END.equals(state)) return END;
            int k = Integer.parseInt(state);
            return k >= size ? END : String.valueOf(k + 1);
        }

        boolean isRunning() {
            return !done.isDone();
        }
    }
}
