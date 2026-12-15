package com.scivicslab.chatui.core.actor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One row of a conversation's right-pane Workflow ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}): a
 * state of the workflow, with the actions its step runs in order and the row to go to when they all succeed. When one
 * action fails the rest are not run, and the run goes on to the next row.
 *
 * @param actions what the row does, in order; at least one
 * @param next    where to go on success: blank for the next row, {@code end}, or a row number from 1
 */
public record WorkflowRow(List<WorkflowAction> actions, String next) {

    /** The value of {@code next} that ends the run. */
    public static final String END = "end";

    public WorkflowRow {
        actions = actions == null ? List.of() : List.copyOf(actions);
    }

    /** A row of one action. */
    public WorkflowRow(String action, String worker, String provider, String model, String prompt, String next) {
        this(List.of(new WorkflowAction(action, worker, provider, model, prompt)), next);
    }

    /** @return a row that sends {@code prompt} to the conversation itself, as a list saved before rows had actions */
    public static WorkflowRow send(String prompt) {
        return new WorkflowRow(List.of(WorkflowAction.send(prompt)), "");
    }

    /**
     * @return the row a map from JSON or YAML holds: its {@code actions}, or, for a row saved when a row had one
     *         action, the action written in the row itself
     */
    public static WorkflowRow fromMap(Map<?, ?> m) {
        List<WorkflowAction> actions = new ArrayList<>();
        if (m.get("actions") instanceof List<?> list) {
            for (Object a : list) {
                if (a instanceof Map<?, ?> am) actions.add(WorkflowAction.fromMap(am));
            }
        } else {
            actions.add(WorkflowAction.fromMap(m));
        }
        return new WorkflowRow(actions, WorkflowAction.text(m.get("next")));
    }

    /** @return the row as a map, in a fixed order, for YAML */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("actions", actions.stream().map(WorkflowAction::toMap).toList());
        if (!WorkflowAction.blank(next)) m.put("next", next);
        return m;
    }

    /**
     * Checks that every row can run.
     *
     * @throws IllegalArgumentException naming the first row (and action) that cannot, and why
     */
    public static void check(List<WorkflowRow> rows) {
        if (rows == null || rows.isEmpty()) throw new IllegalArgumentException("no row to run");
        Set<String> names = workerNames(rows);
        for (int n = 1; n <= rows.size(); n++) {
            WorkflowRow r = rows.get(n - 1);
            if (r == null || r.actions.isEmpty()) throw new IllegalArgumentException("row " + n + " has no action");
            for (int k = 1; k <= r.actions.size(); k++) {
                String why = r.actions.get(k - 1).problem(names);
                if (why != null) {
                    String where = r.actions.size() > 1 ? "row " + n + ", action " + k : "row " + n;
                    throw new IllegalArgumentException(where + ": " + why);
                }
            }
            String why = r.nextProblem(rows.size());
            if (why != null) throw new IllegalArgumentException("row " + n + ": " + why);
        }
    }

    private String nextProblem(int rows) {
        if (!WorkflowAction.blank(next) && next.startsWith("jexl:")) return "a value may not start with 'jexl:'";
        if (WorkflowAction.blank(next) || END.equals(next.strip())) return null;
        int k;
        try {
            k = Integer.parseInt(next.strip());
        } catch (NumberFormatException e) {
            return "next is a row number, 'end' or blank, not '" + next + "'";
        }
        if (k < 1 || k > rows) return "next row " + k + " is not between 1 and " + rows;
        return null;
    }

    /** @return the names the {@code addWorker} actions of all rows give */
    static Set<String> workerNames(List<WorkflowRow> rows) {
        Set<String> names = new HashSet<>();
        for (WorkflowRow r : rows) {
            if (r == null) continue;
            for (WorkflowAction a : r.actions) {
                if (WorkflowAction.ADD_WORKER.equals(a.action()) && a.worker() != null) names.add(a.worker().strip());
            }
        }
        return names;
    }

    /**
     * @param n    this row's number, from 1
     * @param rows how many rows there are
     * @return the row number to go to on success, from 1; {@code rows + 1} for the end
     */
    int onSuccess(int n, int rows) {
        if (WorkflowAction.blank(next)) return n + 1;
        if (END.equals(next.strip())) return rows + 1;
        return Integer.parseInt(next.strip());
    }
}
