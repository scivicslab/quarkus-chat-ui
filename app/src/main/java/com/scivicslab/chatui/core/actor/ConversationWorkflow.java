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
        return yaml(dispatcher, steps, Map.of());
    }

    /**
     * The workflow for {@code steps}, run with {@code values}
     * ({@code WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01}). Besides what {@link #yaml(String, List)} says:
     * the first transition puts each value into the interpreter's state; a step's second transition goes to the step
     * its {@code onFailure} names; {@code send} and {@code sendTo} keep the reply as {@link #LAST_REPLY}, which
     * {@code check} reads; {@code readList} keeps a file's lines as {@link #LIST}, from which {@code nextItem} takes
     * one as {@link WorkflowAction#ITEM}; and a prompt or path holding {@code {{name}}} is kept as typed in the state
     * and filled in from the state when its action runs, so no typed text becomes part of an expression.
     *
     * <p>{@code ImageReviewLoop_261223_oo01}: a reply is also kept under the {@code into} name of its {@code send} or
     * {@code sendTo}, whose {@code image} goes with the prompt; and {@code limit} counts how often the run came to it,
     * failing past its {@code count}.</p>
     *
     * @param values the values given at the start, by name
     */
    public static String yaml(String dispatcher, List<WorkflowStep> steps, Map<String, String> values) {
        Set<String> names = WorkflowStep.workerNames(steps);
        int size = steps.size();
        List<Map<String, Object>> transitions = new ArrayList<>();
        List<Map<String, Object>> start = new ArrayList<>();
        start.add(own("carryOn"));
        // Every key a later action reads is there from the start, so reading one never fails for being absent.
        start.add(put(LAST_REPLY, ""));
        start.add(put(LIST, ""));
        start.add(put(WorkflowAction.ITEM, ""));
        // A name an action keeps its result under holds "" until the action has run.
        for (String name : new java.util.TreeSet<>(WorkflowStep.keptNames(steps))) start.add(put(paramKey(name), ""));
        // Every run counts its limits from the start.
        for (int n = 1; n <= size; n++) {
            List<WorkflowAction> actions = steps.get(n - 1).actions();
            for (int k = 1; k <= actions.size(); k++) {
                if (WorkflowAction.LIMIT.equals(actions.get(k - 1).action())) start.add(put(limitKey(n, k), ""));
            }
        }
        values.forEach((name, value) -> start.add(put(paramKey(name), value == null ? "" : value)));
        transitions.add(transition("0", "1", "start", start));
        for (int n = 1; n <= size; n++) {
            WorkflowStep step = steps.get(n - 1);
            String from = String.valueOf(n);
            List<Map<String, Object>> actions = new ArrayList<>();
            for (int k = 1; k <= step.actions().size(); k++) {
                actions.addAll(actionsOf(step.actions().get(k - 1), dispatcher, names, limitKey(n, k)));
            }
            transitions.add(transition(from, state(step.onSuccess(n, size), size), "step-" + n, actions));
            transitions.add(transition(from, state(step.onFailure(n, size), size), "skip-" + n, List.of(own("carryOn"))));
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

    /**
     * The workflow actions of one step action; {@code addWorker} also keeps the new worker's full name under its name.
     *
     * @param limitKey where the state counts how often the run came to this action, when it is a {@code limit}
     */
    private static List<Map<String, Object>> actionsOf(WorkflowAction step, String dispatcher, Set<String> names,
                                                       String limitKey) {
        switch (step.action()) {
            case WorkflowAction.CHECK -> {
                return List.of(own("checkState", List.of(LAST_REPLY, step.expect().strip())));
            }
            case WorkflowAction.NEXT_ITEM -> {
                return List.of(own("takeNext", List.of(LIST, WorkflowAction.ITEM)));
            }
            case WorkflowAction.LIMIT -> {
                return List.of(own("countUp", List.of(limitKey, step.count().strip())));
            }
            default -> { }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Object filled = fill(out, TEMPLATE, step.template());
        Map<String, Object> args = new LinkedHashMap<>();
        String actor = dispatcher;
        String method = step.action();
        switch (step.action()) {
            case WorkflowAction.SEND -> args.put("prompt", filled);
            case WorkflowAction.SEND_TO -> {
                args.put("worker", workerArg(step.worker(), names));
                args.put("prompt", filled);
            }
            case WorkflowAction.READ_LIST -> {
                actor = FILES;
                method = "read";
                args.put("path", filled);
            }
            case WorkflowAction.ADD_WORKER -> {
                args.put("provider", step.provider() == null ? "" : step.provider().strip());
                args.put("model", step.model() == null ? "" : step.model().strip());
            }
            case WorkflowAction.REMOVE_WORKER -> args.put("worker", workerArg(step.worker(), names));
            case WorkflowAction.IMAGE -> {
                args.put("graph", step.path().strip());
                args.put("prompt", filled);
                args.put("image", fill(out, TEMPLATE_IMAGE, step.image() == null ? "" : step.image().strip()));
            }
            default -> throw new IllegalArgumentException("unknown action " + step.action());
        }
        // Only when the step names an image, so that a name with nothing under it yet is told from no image at all.
        if (step.sends() && !WorkflowAction.blank(step.image())) {
            args.put("image", fill(out, TEMPLATE_IMAGE, step.image().strip()));
        }
        Map<String, Object> action = new LinkedHashMap<>();
        // By its full name: the conversation's own actor, the parent of both, is a plain actor and not an IIActor,
        // so a path relative to the interpreter ("../") does not reach it. The full name is unique to the conversation.
        action.put("actor", actor);
        action.put("method", method);
        action.put("arguments", args);
        // Direct: the call is made on the interpreter's mailbox virtual thread, which waits there for the dispatcher.
        action.put("execution", "direct");
        out.add(action);
        // What the action answered is kept where the later actions look for it.
        switch (step.action()) {
            case WorkflowAction.ADD_WORKER -> out.add(put(workerKey(step.worker().strip()), "jexl:result"));
            case WorkflowAction.SEND, WorkflowAction.SEND_TO -> {
                out.add(put(LAST_REPLY, "jexl:result"));
                // From the state: the result is now that of the action that kept the reply.
                if (!WorkflowAction.blank(step.into())) {
                    out.add(put(paramKey(step.into().strip()), "jexl:state.getString(\"" + LAST_REPLY + "\")"));
                }
            }
            case WorkflowAction.READ_LIST -> out.add(put(LIST, "jexl:result"));
            case WorkflowAction.IMAGE -> out.add(put(paramKey(step.into().strip()), "jexl:result"));
            default -> { }
        }
        return out;
    }

    /**
     * A text with {@code {{name}}} is kept as typed at {@code key}, then read back with each name replaced by its value
     * in the state, so no typed text becomes part of an expression.
     *
     * @param out where the action that keeps the text is added
     * @return the text itself when it holds no name; else the expression that reads it back filled in
     */
    private static Object fill(List<Map<String, Object>> out, String key, String text) {
        List<String> holes = WorkflowAction.placeholders(text);
        if (holes.isEmpty()) return text;
        out.add(put(key, text));
        StringBuilder expr = new StringBuilder("jexl:state.getString(\"" + key + "\")");
        for (String name : holes) {
            String from = WorkflowAction.ITEM.equals(name) ? WorkflowAction.ITEM : paramKey(name);
            expr.append(".replace(\"{{").append(name).append("}}\", state.getString(\"").append(from).append("\"))");
        }
        return expr.toString();
    }

    /** Where the interpreter's state keeps the reply of the latest {@code send} or {@code sendTo}. */
    static final String LAST_REPLY = "lastReply";
    /** Where it keeps the lines {@code readList} read that {@code nextItem} has not taken yet. */
    static final String LIST = "list";
    /** Where it keeps, as typed, the prompt or path being filled in. */
    static final String TEMPLATE = "template";
    /** Where it keeps, as typed, the path of an image action's input image, or of a sent image, being filled in. */
    static final String TEMPLATE_IMAGE = "template_image";
    /** The actor a workflow reads files through, inside the instance's readable range. */
    static final String FILES = com.scivicslab.turingworkflow.plugins.rstframe.FileGate.ACTOR;

    /** @return where the interpreter's state counts how often the run came to action {@code k} of step {@code n} */
    static String limitKey(int n, int k) {
        return "limit_" + n + "_" + k;
    }

    /** @return where the interpreter's state keeps the value given at the start under {@code name} */
    static String paramKey(String name) {
        return "param_" + name;
    }

    /** An action of the interpreter itself that puts {@code value} into its state at {@code key}. */
    private static Map<String, Object> put(String key, String value) {
        Map<String, Object> keep = new LinkedHashMap<>();
        keep.put("path", key);
        keep.put("value", value);
        return own("putJson", keep);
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
        return own(method, List.of());
    }

    private static Map<String, Object> own(String method, Object arguments) {
        Map<String, Object> action = new LinkedHashMap<>();
        action.put("actor", "this");
        action.put("method", method);
        action.put("arguments", arguments);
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
        return start(system, chat, steps, Map.of());
    }

    /**
     * Starts running {@code steps} with the values given for the list's parameters.
     *
     * @param values the values, by name; a prompt or a path holds one as {@code {{name}}}
     * @throws IllegalArgumentException naming the first step that cannot run, or the value that may not be given
     * @throws IllegalStateException    when the conversation has no interpreter, or is still running an earlier list
     */
    public static CompletableFuture<String> start(IIActorSystem system, String chat, List<WorkflowStep> steps,
                                                  Map<String, String> values) {
        values.forEach((name, value) -> {
            String why = WorkflowParam.nameProblem(name);
            if (why != null) throw new IllegalArgumentException(why);
            if (value != null && value.startsWith("jexl:")) {
                throw new IllegalArgumentException("the value of " + name + " may not start with 'jexl:'");
            }
        });
        WorkflowStep.check(steps, values.keySet());
        PlanRunnerIIAR interpreter = interpreterOf(system, chat)
                .orElseThrow(() -> new IllegalStateException("no workflow interpreter for " + chat));
        String yaml = yaml(chat + WorkflowActionDispatcher.SUFFIX, steps, values);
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
