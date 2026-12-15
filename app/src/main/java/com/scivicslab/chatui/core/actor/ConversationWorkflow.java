package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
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
 * Runs the prompts a person lined up in a conversation's right-pane Workflow, one after another
 * ({@code ConversationWorkflowPanel_261215_oo01}).
 *
 * <p>The prompts become a Turing workflow with one {@code chats.ask} step per prompt. That action
 * puts the prompt into the conversation's prompt queue, the same way {@code ask_chat} does, and
 * waits for the reply of that turn, so the next prompt goes in only after the previous one has
 * been answered. A prompt that gets no reply ends the run.</p>
 *
 * <p>The workflow runs on a {@link PlanRunner} that is a child of the conversation's own actor,
 * named {@code <conversation>.workflow}; it is made at the first run and reused after that. One
 * conversation runs one list at a time.</p>
 *
 * <p>A plain POJO meant to live in one actor: every method is called on that actor's thread. The
 * runner reports each step and the end of the run back to this actor with {@code tell}, so the
 * statuses are only ever touched here, and a run's {@link #start future} completes after its last
 * status has been recorded.</p>
 */
public final class ConversationWorkflow {

    private static final Logger LOG = Logger.getLogger(ConversationWorkflow.class.getName());

    /** Where a prompt of a run is. */
    public enum Status { WAITING, RUNNING, DONE, FAILED }

    /**
     * What a run looks like at one moment.
     *
     * @param running  whether it has not ended yet
     * @param statuses each prompt's status, in order
     * @param outcome  how it ended, empty while it runs
     */
    public record Snapshot(boolean running, List<Status> statuses, String outcome) { }

    /** What the runner's name adds to the conversation's name. */
    public static final String RUNNER_SUFFIX = ".workflow";

    /** The step listener's line for a prompt's own transition, e.g. {@code step 0 prompt-1 [0 -> 1] ok}. */
    private static final Pattern PROMPT_STEP =
            Pattern.compile("^step \\d+ prompt-(\\d+) \\[[^\\]]*\\] (ok|failed)");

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
     * The workflow for {@code prompts}: state {@code i-1 -> i} asks prompt {@code i}; a failed ask
     * falls through to {@code reportFailure}; the last state goes to {@code end} with {@code finish}.
     *
     * @param chat    the conversation's full name, which every prompt goes to
     * @param waiter  who waits for each reply: the runner's own name
     * @param prompts the prompts, in order, as typed
     * @return the workflow as YAML; every prompt is quoted by the dumper, so it arrives as typed
     */
    public static String yaml(String chat, String waiter, List<String> prompts) {
        List<Map<String, Object>> steps = new ArrayList<>();
        for (int i = 1; i <= prompts.size(); i++) {
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("chat", chat);
            args.put("prompt", prompts.get(i - 1));
            args.put("waiter", waiter);
            Map<String, Object> ask = new LinkedHashMap<>();
            ask.put("actor", "chats");
            ask.put("method", "ask");
            ask.put("arguments", args);
            steps.add(step(String.valueOf(i - 1), String.valueOf(i), "prompt-" + i, ask));
            steps.add(step(String.valueOf(i - 1), "end", "give-up-" + i, own("reportFailure")));
        }
        steps.add(step(String.valueOf(prompts.size()), "end", "finish", own("finish")));

        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("name", "conversation-workflow");
        doc.put("steps", steps);
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setDefaultScalarStyle(DumperOptions.ScalarStyle.DOUBLE_QUOTED);
        options.setWidth(Integer.MAX_VALUE);
        return new Yaml(options).dump(doc);
    }

    private static Map<String, Object> step(String from, String to, String label, Map<String, Object> action) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("states", List.of(from, to));
        step.put("label", label);
        step.put("actions", List.of(action));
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
     * Starts running {@code prompts} into {@code chat}.
     *
     * @param chat    the conversation's full name; its actor becomes the runner's parent
     * @param prompts the prompts, in order; none may be blank
     * @return completed with the run's outcome once the run has ended and its statuses are final
     * @throws IllegalArgumentException when there is no prompt, one is blank, or one starts with
     *                                  {@code jexl:} (the workflow would evaluate it instead of sending it)
     * @throws IllegalStateException    when the conversation is still running an earlier list
     */
    public CompletableFuture<String> start(String chat, List<String> prompts) {
        if (prompts == null || prompts.isEmpty()) throw new IllegalArgumentException("no prompt to run");
        for (String p : prompts) {
            if (p == null || p.isBlank()) throw new IllegalArgumentException("a prompt is empty");
            if (p.startsWith("jexl:")) throw new IllegalArgumentException("a prompt may not start with 'jexl:'");
        }
        Run previous = runs.get(chat);
        if (previous != null && previous.isRunning()) {
            throw new IllegalStateException("a workflow is already running in " + chat);
        }
        Run run = new Run(prompts.size());
        runs.put(chat, run);
        PlanRunnerIIAR runnerRef = runnerOf(chat);
        go(self, runnerRef, run, yaml(chat, runnerRef.getName(), prompts));
        return run.done;
    }

    /** @return the latest run in {@code chat} since start-up, if any */
    public Optional<Snapshot> snapshot(String chat) {
        Run run = runs.get(chat);
        if (run == null) return Optional.empty();
        return Optional.of(new Snapshot(run.isRunning(), List.of(run.statuses.clone()),
                run.isRunning() ? "" : run.done.getNow("")));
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
        if (run.isRunning() && run.statuses[0] == Status.WAITING) run.statuses[0] = Status.RUNNING;
    }

    /** Follows one line of the runner's step listener. */
    void stepped(Run run, String line) {
        Matcher m = PROMPT_STEP.matcher(line);
        if (!m.find()) return;
        int i = Integer.parseInt(m.group(1)) - 1;
        if (i < 0 || i >= run.statuses.length) return;
        if ("ok".equals(m.group(2))) {
            run.statuses[i] = Status.DONE;
            if (i + 1 < run.statuses.length) run.statuses[i + 1] = Status.RUNNING;
        } else {
            run.statuses[i] = Status.FAILED;
        }
    }

    /** Ends the run: a prompt still marked running did not finish. */
    void ended(Run run, String outcome) {
        for (int i = 0; i < run.statuses.length; i++) {
            if (run.statuses[i] == Status.RUNNING) run.statuses[i] = Status.FAILED;
        }
        run.done.complete(outcome);
    }

    /** One run of a list of prompts; touched only on the owning actor's thread. */
    static final class Run {
        final Status[] statuses;
        final CompletableFuture<String> done = new CompletableFuture<>();

        Run(int size) {
            statuses = new Status[size];
            Arrays.fill(statuses, Status.WAITING);
        }

        boolean isRunning() {
            return !done.isDone();
        }
    }
}
