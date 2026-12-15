package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.AttributeKey;
import com.scivicslab.turingworkflow.workflow.IIActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Runs the steps a person lined up in a conversation's right-pane Workflow
 * ({@code ConversationWorkflowPanel_261215_oo01}, {@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}).
 *
 * <p>Each conversation has two children for it, made with the conversation and removed with it ({@link #attach}):</p>
 * <ul>
 *   <li>{@code <conversation>.workflowInterpreter}, a {@link PlanRunner}, which only moves the workflow from state to
 *       state. State {@code n} is step {@code n}, so its own current state is the step it is in.</li>
 *   <li>{@code <conversation>.workflowActionDispatcher}, a {@link WorkflowActionDispatcher}, which does the actions:
 *       {@code send} puts a prompt into the conversation's own prompt queue, the same way {@code ask_chat} does, and
 *       waits for the reply of that turn; {@code sendTo} does the same with one of its workers; {@code addWorker} and
 *       {@code removeWorker} make and delete a worker.</li>
 * </ul>
 *
 * <p>A step whose actions all succeed goes to the step it names (the next one by default); when one fails, by an error
 * or by no reply in time, the rest are not run and the run goes to the next step. A conversation runs one list at a
 * time. This class holds nothing: what a run is doing is the interpreter's own state.</p>
 */
public final class ConversationWorkflow {

    private static final Logger LOG = Logger.getLogger(ConversationWorkflow.class.getName());

    /** The current state once the run has reached the end. */
    public static final String END = "end";

    /** What the interpreter's actor name adds to the conversation's name. */
    public static final String INTERPRETER_SUFFIX = ".workflowInterpreter";

    private ConversationWorkflow() { }

    /**
     * What a run looks like at one moment.
     *
     * @param running whether it has not ended yet
     * @param current the interpreter's current state: the number of the step (from 1) it is in, {@code 0} before the
     *                first, or {@link #END}. A run that stopped before the end stays where it stopped.
     * @param outcome how it ended, empty while it runs
     */
    public record Snapshot(boolean running, String current, String outcome) { }

    /**
     * Makes the conversation's {@code workflowInterpreter} and {@code workflowActionDispatcher} as children of its
     * actor, so they are removed with it.
     *
     * @param chat          the conversation's full name, which is its actor's name
     * @param conversations what the dispatcher does the actions with
     */
    public static void attach(IIActorSystem system, String chat, WorkflowActionDispatcher.Conversations conversations) {
        ActorRef<?> parent = system.getActor(chat);
        if (parent == null) throw new IllegalStateException("no actor for the conversation " + chat);
        String interpreterName = chat + INTERPRETER_SUFFIX;
        String dispatcherName = chat + WorkflowActionDispatcher.SUFFIX;
        adopt(system, parent, new PlanRunnerIIAR(interpreterName, new PlanRunner(interpreterName, system), system));
        adopt(system, parent, new WorkflowActionDispatcherIIAR(dispatcherName,
                new WorkflowActionDispatcher(chat, dispatcherName, conversations), system));
    }

    /** Puts a ready-made actor under {@code parent}: its parent's name, its place in the parent's children, the registry. */
    private static void adopt(IIActorSystem system, ActorRef<?> parent, IIActorRef<?> child) {
        child.setParentName(parent.getName());
        parent.getNamesOfChildren().add(child.getName());
        system.addIIActor(child);
    }

    /**
     * The workflow for {@code steps} ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}). It leaves state
     * {@code 0} for step 1; step {@code n} runs from state {@code n} as two transitions: its actions, going to the state
     * of the step it names on success, and then {@code carryOn}, going to the next step, which the engine takes when an
     * action failed. After the last step comes {@code end}.
     *
     * @param dispatcher the conversation's {@code workflowActionDispatcher}, the interpreter's sibling
     * @param steps      the steps, already {@link WorkflowStep#check checked}
     * @return the workflow as YAML; every value is quoted by the dumper, so a prompt arrives as typed
     */
    public static String yaml(String dispatcher, List<WorkflowStep> steps) {
        Set<String> names = WorkflowStep.workerNames(steps);
        int size = steps.size();
        List<Map<String, Object>> transitions = new ArrayList<>();
        transitions.add(transition("0", "1", "start", List.of(own("carryOn"))));
        for (int n = 1; n <= size; n++) {
            WorkflowStep step = steps.get(n - 1);
            String from = String.valueOf(n);
            List<Map<String, Object>> actions = new ArrayList<>();
            for (WorkflowAction a : step.actions()) actions.addAll(actionsOf(a, dispatcher, names));
            transitions.add(transition(from, state(step.onSuccess(n, size), size), "step-" + n, actions));
            transitions.add(transition(from, state(n + 1, size), "skip-" + n, List.of(own("carryOn"))));
        }

        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("name", "conversation-workflow");
        doc.put("steps", transitions);
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setDefaultScalarStyle(DumperOptions.ScalarStyle.DOUBLE_QUOTED);
        options.setWidth(Integer.MAX_VALUE);
        return new Yaml(options).dump(doc);
    }

    /** @return the state of step {@code n}, or {@link #END} past the last */
    private static String state(int n, int size) {
        return n > size ? END : String.valueOf(n);
    }

    /** The workflow actions of one step action; {@code addWorker} also keeps the new worker's full name under its name. */
    private static List<Map<String, Object>> actionsOf(WorkflowAction step, String dispatcher, Set<String> names) {
        Map<String, Object> args = new LinkedHashMap<>();
        switch (step.action()) {
            case WorkflowAction.SEND -> args.put("prompt", step.prompt());
            case WorkflowAction.SEND_TO -> {
                args.put("worker", workerArg(step.worker(), names));
                args.put("prompt", step.prompt());
            }
            case WorkflowAction.ADD_WORKER -> {
                args.put("provider", step.provider() == null ? "" : step.provider().strip());
                args.put("model", step.model() == null ? "" : step.model().strip());
            }
            case WorkflowAction.REMOVE_WORKER -> args.put("worker", workerArg(step.worker(), names));
            default -> throw new IllegalArgumentException("unknown action " + step.action());
        }
        Map<String, Object> action = new LinkedHashMap<>();
        // By its full name: the conversation's own actor, the parent of both, is a plain actor and not an IIActor,
        // so a path relative to the interpreter ("../") does not reach it. The full name is unique to the conversation.
        action.put("actor", dispatcher);
        action.put("method", step.action());
        action.put("arguments", args);
        // Direct: the call is made on the interpreter's mailbox virtual thread, which waits there for the dispatcher.
        action.put("execution", "direct");
        if (!WorkflowAction.ADD_WORKER.equals(step.action())) return List.of(action);
        Map<String, Object> keep = new LinkedHashMap<>();
        keep.put("path", workerKey(step.worker().strip()));
        keep.put("value", "jexl:result");
        Map<String, Object> put = new LinkedHashMap<>();
        put.put("actor", "this");
        put.put("method", "putJson");
        put.put("arguments", keep);
        put.put("execution", "direct");
        return List.of(action, put);
    }

    /** A worker an {@code addWorker} action named is read from the interpreter's state; anything else is a conversation's id. */
    private static String workerArg(String worker, Set<String> names) {
        String w = worker.strip();
        return names.contains(w) ? "jexl:state.getString(\"" + workerKey(w) + "\")" : w;
    }

    /** @return where the interpreter's state keeps the full name of the worker an {@code addWorker} action named */
    static String workerKey(String name) {
        return "worker_" + name;
    }

    private static Map<String, Object> transition(String from, String to, String label, List<Map<String, Object>> actions) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("states", List.of(from, to));
        t.put("label", label);
        t.put("actions", actions);
        return t;
    }

    /** A step of the interpreter itself; direct, because the run itself occupies the interpreter's mailbox. */
    private static Map<String, Object> own(String method) {
        Map<String, Object> action = new LinkedHashMap<>();
        action.put("actor", "this");
        action.put("method", method);
        action.put("arguments", List.of());
        action.put("execution", "direct");
        return action;
    }

    /**
     * The latest run of a conversation's interpreter, kept on the interpreter's actor: the future its mailbox completes
     * with the run's outcome once the run is over.
     */
    private record Run(CompletableFuture<String> outcome) { }

    private static final AttributeKey<Run> RUN = AttributeKey.of("conversationWorkflowRun", Run.class);

    /**
     * Starts running {@code steps} in the conversation's {@code workflowInterpreter}, as one message of its mailbox.
     *
     * @param chat  the conversation's full name
     * @param steps the steps, in order
     * @return completed with the run's outcome once the run has ended and its current state is final
     * @throws IllegalArgumentException naming the first step that cannot run
     * @throws IllegalStateException    when the conversation has no interpreter, or is still running an earlier list
     */
    public static CompletableFuture<String> start(IIActorSystem system, String chat, List<WorkflowStep> steps) {
        WorkflowStep.check(steps);
        PlanRunnerIIAR interpreter = interpreterOf(system, chat)
                .orElseThrow(() -> new IllegalStateException("no workflow interpreter for " + chat));
        String yaml = yaml(chat + WorkflowActionDispatcher.SUFFIX, steps);
        // Refused at once rather than queued behind a run that still occupies the mailbox.
        Run before = interpreter.getAttribute(RUN);
        if (before != null && !before.outcome().isDone()) {
            throw new IllegalStateException("a workflow is already running in " + chat);
        }
        String name = interpreter.getName();
        CompletableFuture<String> outcome = interpreter.ask(i -> run(name, (PlanRunner) i, yaml));
        interpreter.putAttribute(RUN, new Run(outcome));
        return outcome;
    }

    /** Puts the interpreter back at state {@code 0}, loads the workflow and runs it to the end, in its mailbox. */
    private static String run(String name, PlanRunner runner, String yaml) {
        try {
            runner.reset();
            runner.readYaml(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
            var result = runner.runUntilEnd();
            return result.isSuccess()
                    ? (runner.lastResult() != null ? runner.lastResult() : "(workflow finished)")
                    : "(workflow did not finish: " + result.getResult() + ")";
        } catch (Throwable t) {
            LOG.log(Level.WARNING, "workflow " + name + " failed", t);
            return "(workflow failed: " + t + ")";
        }
    }

    /**
     * @return the latest run in the conversation since it was opened; empty before the first. Whether it runs is read
     *         first, so a run that is over shows the state it ended in.
     */
    public static Optional<Snapshot> snapshot(IIActorSystem system, String chat) {
        return interpreterOf(system, chat).flatMap(interpreter -> {
            Run run = interpreter.getAttribute(RUN);
            if (run == null) return Optional.empty();
            boolean running = !run.outcome().isDone();
            String current = now(interpreter, PlanRunner::getCurrentState);
            return Optional.of(new Snapshot(running, current, running ? "" : run.outcome().getNow("")));
        });
    }

    private static Optional<PlanRunnerIIAR> interpreterOf(IIActorSystem system, String chat) {
        IIActorRef<?> ref = system.getIIActor(chat + INTERPRETER_SUFFIX);
        return ref instanceof PlanRunnerIIAR interpreter ? Optional.of(interpreter) : Optional.empty();
    }

    /**
     * Asks the interpreter at once, outside its mailbox, which a run occupies; only for what the interpreter keeps safe
     * to read from another thread (its current state).
     */
    private static <R> R now(PlanRunnerIIAR interpreter, java.util.function.Function<PlanRunner, R> question) {
        try {
            return interpreter.askNow(i -> question.apply((PlanRunner) i)).get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            throw new IllegalStateException(String.valueOf(e.getCause()), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        } catch (TimeoutException e) {
            throw new IllegalStateException(interpreter.getName() + " did not answer", e);
        }
    }
}
