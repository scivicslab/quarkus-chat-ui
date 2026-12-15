package com.scivicslab.chatui.core.actor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One step of a conversation's right-pane Workflow ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}): a
 * state of the workflow, with the actions it runs in order and the step to go to when they all succeed. When one
 * action fails the rest are not run, and the run goes on to the next step.
 *
 * @param actions what the step does, in order; at least one
 * @param next    where to go on success: blank for the next step, {@code end}, or a step number from 1
 */
public record WorkflowStep(List<WorkflowAction> actions, String next) {

    /** The value of {@code next} that ends the run. */
    public static final String END = "end";

    public WorkflowStep {
        actions = actions == null ? List.of() : List.copyOf(actions);
    }

    /** A step of one action. */
    public WorkflowStep(String action, String worker, String provider, String model, String prompt, String next) {
        this(List.of(new WorkflowAction(action, worker, provider, model, prompt)), next);
    }

    /** @return a step that sends {@code prompt} to the conversation itself, as a list saved before steps had actions */
    public static WorkflowStep send(String prompt) {
        return new WorkflowStep(List.of(WorkflowAction.send(prompt)), "");
    }

    /**
     * @return the step a map from JSON or YAML holds: its {@code actions}, or, for a step saved when a step had one
     *         action, the action written in the step itself
     */
    public static WorkflowStep fromMap(Map<?, ?> m) {
        List<WorkflowAction> actions = new ArrayList<>();
        if (m.get("actions") instanceof List<?> list) {
            for (Object a : list) {
                if (a instanceof Map<?, ?> am) actions.add(WorkflowAction.fromMap(am));
            }
        } else {
            actions.add(WorkflowAction.fromMap(m));
        }
        return new WorkflowStep(actions, WorkflowAction.text(m.get("next")));
    }

    /** @return the step as a map, in a fixed order, for YAML */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("actions", actions.stream().map(WorkflowAction::toMap).toList());
        if (!WorkflowAction.blank(next)) m.put("next", next);
        return m;
    }

    /**
     * Checks that every step can run.
     *
     * @throws IllegalArgumentException naming the first step (and action) that cannot, and why
     */
    public static void check(List<WorkflowStep> steps) {
        if (steps == null || steps.isEmpty()) throw new IllegalArgumentException("no step to run");
        Set<String> names = workerNames(steps);
        for (int n = 1; n <= steps.size(); n++) {
            WorkflowStep r = steps.get(n - 1);
            if (r == null || r.actions.isEmpty()) throw new IllegalArgumentException("step " + n + " has no action");
            for (int k = 1; k <= r.actions.size(); k++) {
                String why = r.actions.get(k - 1).problem(names);
                if (why != null) {
                    String where = r.actions.size() > 1 ? "step " + n + ", action " + k : "step " + n;
                    throw new IllegalArgumentException(where + ": " + why);
                }
            }
            String why = r.nextProblem(steps.size());
            if (why != null) throw new IllegalArgumentException("step " + n + ": " + why);
        }
    }

    private String nextProblem(int rows) {
        if (!WorkflowAction.blank(next) && next.startsWith("jexl:")) return "a value may not start with 'jexl:'";
        if (WorkflowAction.blank(next) || END.equals(next.strip())) return null;
        int k;
        try {
            k = Integer.parseInt(next.strip());
        } catch (NumberFormatException e) {
            return "next is a step number, 'end' or blank, not '" + next + "'";
        }
        if (k < 1 || k > rows) return "next step " + k + " is not between 1 and " + rows;
        return null;
    }

    /** @return the names the {@code addWorker} actions of all steps give */
    static Set<String> workerNames(List<WorkflowStep> steps) {
        Set<String> names = new HashSet<>();
        for (WorkflowStep r : steps) {
            if (r == null) continue;
            for (WorkflowAction a : r.actions) {
                if (WorkflowAction.ADD_WORKER.equals(a.action()) && a.worker() != null) names.add(a.worker().strip());
            }
        }
        return names;
    }

    /**
     * @param n    this step's number, from 1
     * @param rows how many steps there are
     * @return the step number to go to on success, from 1; {@code rows + 1} for the end
     */
    int onSuccess(int n, int rows) {
        if (WorkflowAction.blank(next)) return n + 1;
        if (END.equals(next.strip())) return rows + 1;
        return Integer.parseInt(next.strip());
    }
}
