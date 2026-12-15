package com.scivicslab.chatui.core.actor;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One row of a conversation's right-pane Workflow ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}): one
 * action with its arguments, and the row to go to when it succeeds. A row whose action fails goes on to the next row.
 *
 * @param action   {@link #SEND}, {@link #SEND_TO}, {@link #ADD_WORKER} or {@link #REMOVE_WORKER}
 * @param worker   for {@code addWorker} the name the later rows call the new worker by; for {@code sendTo} and
 *                 {@code removeWorker} such a name, or a conversation's id
 * @param provider for {@code addWorker}: the provider, blank for {@code create_chat}'s default
 * @param model    for {@code addWorker}: the model, blank for the provider's default
 * @param prompt   for {@code send} and {@code sendTo}: what to send, as typed
 * @param next     where to go on success: blank for the next row, {@code end}, or a row number from 1
 */
public record WorkflowRow(String action, String worker, String provider, String model, String prompt, String next) {

    public static final String SEND = "send";
    public static final String SEND_TO = "sendTo";
    public static final String ADD_WORKER = "addWorker";
    public static final String REMOVE_WORKER = "removeWorker";
    public static final List<String> ACTIONS = List.of(SEND, SEND_TO, ADD_WORKER, REMOVE_WORKER);

    /** The value of {@code next} that ends the run. */
    public static final String END = "end";

    /** A name {@code addWorker} gives: it is also a key of the runner's state, and never looks like an id. */
    private static final Pattern WORKER_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    /** A conversation's id: {@code 52}, {@code chat-52} or {@code project1/chat-52}. */
    private static final Pattern CHAT_ID = Pattern.compile("([A-Za-z0-9_.-]+/)?(chat-)?[A-Za-z0-9_-]+");

    /** @return a row that sends {@code prompt} to the conversation itself, as a list saved before rows had actions */
    public static WorkflowRow send(String prompt) {
        return new WorkflowRow(SEND, "", "", "", prompt, "");
    }

    /**
     * @return the row a map from JSON or YAML holds; a missing action is {@code send}, every other value is text
     */
    public static WorkflowRow fromMap(Map<?, ?> m) {
        String action = text(m.get("action"));
        return new WorkflowRow(action.isBlank() ? SEND : action, text(m.get("worker")), text(m.get("provider")),
                text(m.get("model")), text(m.get("prompt")), text(m.get("next")));
    }

    /** @return the row as a map holding only the values it uses, in a fixed order, for YAML */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", action);
        putIfSet(m, "worker", worker);
        putIfSet(m, "provider", provider);
        putIfSet(m, "model", model);
        putIfSet(m, "prompt", prompt);
        putIfSet(m, "next", next);
        return m;
    }

    /**
     * Checks that every row can run.
     *
     * @throws IllegalArgumentException naming the first row that cannot, and why
     */
    public static void check(List<WorkflowRow> rows) {
        if (rows == null || rows.isEmpty()) throw new IllegalArgumentException("no row to run");
        Set<String> names = workerNames(rows);
        for (int n = 1; n <= rows.size(); n++) {
            WorkflowRow r = rows.get(n - 1);
            if (r == null) throw new IllegalArgumentException("row " + n + " is empty");
            String why = r.problem(names, rows.size());
            if (why != null) throw new IllegalArgumentException("row " + n + ": " + why);
        }
    }

    private String problem(Set<String> names, int rows) {
        if (!ACTIONS.contains(action)) return "unknown action '" + action + "'; choose one of " + String.join(", ", ACTIONS);
        for (String v : new String[] {worker, provider, model, prompt, next}) {
            if (v != null && v.startsWith("jexl:")) return "a value may not start with 'jexl:'";
        }
        if ((SEND.equals(action) || SEND_TO.equals(action)) && blank(prompt)) return "the prompt is empty";
        if (ADD_WORKER.equals(action) && (worker == null || !WORKER_NAME.matcher(worker.strip()).matches())) {
            return "give the worker a name of letters, digits and '_', starting with a letter";
        }
        if ((SEND_TO.equals(action) || REMOVE_WORKER.equals(action))) {
            if (blank(worker)) return "name the worker";
            String w = worker.strip();
            if (!names.contains(w) && !CHAT_ID.matcher(w).matches()) {
                return "the worker '" + w + "' is neither a name an addWorker row gives nor a conversation's id";
            }
        }
        if (!blank(next) && !END.equals(next.strip())) {
            int k;
            try {
                k = Integer.parseInt(next.strip());
            } catch (NumberFormatException e) {
                return "next is a row number, 'end' or blank, not '" + next + "'";
            }
            if (k < 1 || k > rows) return "next row " + k + " is not between 1 and " + rows;
        }
        return null;
    }

    /** @return the names the {@code addWorker} rows give */
    static Set<String> workerNames(List<WorkflowRow> rows) {
        Set<String> names = new HashSet<>();
        for (WorkflowRow r : rows) {
            if (r != null && ADD_WORKER.equals(r.action) && r.worker != null) names.add(r.worker.strip());
        }
        return names;
    }

    /**
     * @param n    this row's number, from 1
     * @param rows how many rows there are
     * @return the row number to go to on success, from 1; {@code rows + 1} for the end
     */
    int onSuccess(int n, int rows) {
        if (blank(next)) return n + 1;
        if (END.equals(next.strip())) return rows + 1;
        return Integer.parseInt(next.strip());
    }

    private static void putIfSet(Map<String, Object> m, String key, String value) {
        if (!blank(value)) m.put(key, value);
    }

    private static String text(Object o) {
        return o == null ? "" : o.toString();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
