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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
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
 */
public final class ConversationWorkflow {

    private static final Logger LOG = Logger.getLogger(ConversationWorkflow.class.getName());

    /** Where a prompt of a run is. */
    public enum Status { WAITING, RUNNING, DONE, FAILED }

    /** What the runner's name adds to the conversation's name. */
    public static final String RUNNER_SUFFIX = ".workflow";

    /** The step listener's line for a prompt's own transition, e.g. {@code step 0 prompt-1 [0 -> 1] ok}. */
    private static final Pattern PROMPT_STEP =
            Pattern.compile("^step \\d+ prompt-(\\d+) \\[[^\\]]*\\] (ok|failed)");

    private final IIActorSystem system;
    /** The latest run of each conversation, by the conversation's full name. */
    private final Map<String, Run> runs = new ConcurrentHashMap<>();

    /** @param system where the conversations, {@code chats} and the runners are */
    public ConversationWorkflow(IIActorSystem system) {
        this.system = system;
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
     * @return the run, whose statuses follow the prompts as they go
     * @throws IllegalArgumentException when there is no prompt, one is blank, or one starts with
     *                                  {@code jexl:} (the workflow would evaluate it instead of sending it)
     * @throws IllegalStateException    when the conversation is still running an earlier list
     */
    public Run start(String chat, List<String> prompts) {
        if (prompts == null || prompts.isEmpty()) throw new IllegalArgumentException("no prompt to run");
        for (String p : prompts) {
            if (p == null || p.isBlank()) throw new IllegalArgumentException("a prompt is empty");
            if (p.startsWith("jexl:")) throw new IllegalArgumentException("a prompt may not start with 'jexl:'");
        }
        Run run = new Run(prompts.size());
        runs.compute(chat, (k, previous) -> {
            if (previous != null && previous.isRunning()) {
                throw new IllegalStateException("a workflow is already running in " + chat);
            }
            return run;
        });
        try {
            PlanRunnerIIAR runnerRef = runnerOf(chat);
            go(runnerRef, run, yaml(chat, runnerRef.getName(), prompts));
        } catch (RuntimeException e) {
            run.end("(workflow could not start: " + e + ")");
            throw e;
        }
        return run;
    }

    /** @return the latest run in {@code chat}, if there was one since start-up */
    public Optional<Run> runOf(String chat) {
        return Optional.ofNullable(runs.get(chat));
    }

    /** The conversation's runner, made under the conversation's actor at the first run. */
    private synchronized PlanRunnerIIAR runnerOf(String chat) {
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

    /** Loads the workflow into the runner and runs it, as one message to the runner (as a project's job does). */
    private static void go(PlanRunnerIIAR runnerRef, Run run, String yaml) {
        runnerRef.tell(interp -> {
            PlanRunner runner = (PlanRunner) interp;
            runner.setDone(run.done);
            runner.setStepListener(run::onStep);
            try {
                runner.clearStop();
                runner.reset();
                runner.readYaml(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
                run.begin();
                var result = runner.runUntilEnd();
                run.end(result.isSuccess()
                        ? (runner.lastResult() != null ? runner.lastResult() : "(workflow finished)")
                        : "(workflow did not finish: " + result.getResult() + ")");
            } catch (Throwable t) {
                LOG.log(Level.WARNING, "workflow " + runnerRef.getName() + " failed", t);
                run.end("(workflow failed: " + t + ")");
            } finally {
                runner.setStepListener(null);
            }
        });
    }

    /** One run of a list of prompts. */
    public static final class Run {
        private final Status[] statuses;
        private final CompletableFuture<String> done = new CompletableFuture<>();

        Run(int size) {
            statuses = new Status[size];
            Arrays.fill(statuses, Status.WAITING);
        }

        /** @return each prompt's status, in order */
        public synchronized List<Status> statuses() {
            return List.of(statuses.clone());
        }

        /** @return completed with the run's outcome when it has ended */
        public CompletableFuture<String> done() {
            return done;
        }

        /** @return whether the run has not ended yet */
        public boolean isRunning() {
            return !done.isDone();
        }

        synchronized void begin() {
            statuses[0] = Status.RUNNING;
        }

        /** Follows one line of the runner's step listener. */
        synchronized void onStep(String line) {
            Matcher m = PROMPT_STEP.matcher(line);
            if (!m.find()) return;
            int i = Integer.parseInt(m.group(1)) - 1;
            if (i < 0 || i >= statuses.length) return;
            if ("ok".equals(m.group(2))) {
                statuses[i] = Status.DONE;
                if (i + 1 < statuses.length) statuses[i + 1] = Status.RUNNING;
            } else {
                statuses[i] = Status.FAILED;
            }
        }

        /** Ends the run: a prompt still marked running did not finish. */
        void end(String outcome) {
            synchronized (this) {
                for (int i = 0; i < statuses.length; i++) {
                    if (statuses[i] == Status.RUNNING) statuses[i] = Status.FAILED;
                }
            }
            done.complete(outcome);
        }
    }
}
