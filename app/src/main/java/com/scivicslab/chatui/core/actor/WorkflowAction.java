package com.scivicslab.chatui.core.actor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One action of a Workflow step ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}): what to do, with its
 * arguments. A step runs its actions in order, as one state of a Turing workflow.
 *
 * @param action   {@link #SEND}, {@link #SEND_TO}, {@link #ADD_WORKER} or {@link #REMOVE_WORKER}
 * @param worker   for {@code addWorker} the name the later actions call the new worker by; for {@code sendTo} and
 *                 {@code removeWorker} such a name, or a conversation's id
 * @param provider for {@code addWorker}: the provider, blank for {@code create_chat}'s default
 * @param model    for {@code addWorker}: the model, blank for the provider's default
 * @param prompt   for {@code send} and {@code sendTo}: what to send, as typed
 */
public record WorkflowAction(String action, String worker, String provider, String model, String prompt) {

    public static final String SEND = "send";
    public static final String SEND_TO = "sendTo";
    public static final String ADD_WORKER = "addWorker";
    public static final String REMOVE_WORKER = "removeWorker";
    public static final List<String> ACTIONS = List.of(SEND, SEND_TO, ADD_WORKER, REMOVE_WORKER);

    /** A name {@code addWorker} gives: it is also a key of the runner's state, and never looks like an id. */
    private static final Pattern WORKER_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    /** A conversation's id: {@code 52}, {@code chat-52} or {@code project1/chat-52}. */
    private static final Pattern CHAT_ID = Pattern.compile("([A-Za-z0-9_.-]+/)?(chat-)?[A-Za-z0-9_-]+");

    /** @return an action that sends {@code prompt} to the conversation itself */
    public static WorkflowAction send(String prompt) {
        return new WorkflowAction(SEND, "", "", "", prompt);
    }

    /** @return the action a map from JSON or YAML holds; a missing action is {@code send}, every other value is text */
    public static WorkflowAction fromMap(Map<?, ?> m) {
        String action = text(m.get("action"));
        return new WorkflowAction(action.isBlank() ? SEND : action, text(m.get("worker")), text(m.get("provider")),
                text(m.get("model")), text(m.get("prompt")));
    }

    /** @return the action as a map holding only the values it uses, in a fixed order, for YAML */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", action);
        putIfSet(m, "worker", worker);
        putIfSet(m, "provider", provider);
        putIfSet(m, "model", model);
        putIfSet(m, "prompt", prompt);
        return m;
    }

    /**
     * @param names the names the {@code addWorker} actions of the whole list give
     * @return why this action cannot run, or {@code null} when it can
     */
    String problem(Set<String> names) {
        if (!ACTIONS.contains(action)) return "unknown action '" + action + "'; choose one of " + String.join(", ", ACTIONS);
        for (String v : new String[] {worker, provider, model, prompt}) {
            if (v != null && v.startsWith("jexl:")) return "a value may not start with 'jexl:'";
        }
        if ((SEND.equals(action) || SEND_TO.equals(action)) && blank(prompt)) return "the prompt is empty";
        if (ADD_WORKER.equals(action) && (worker == null || !WORKER_NAME.matcher(worker.strip()).matches())) {
            return "give the worker a name of letters, digits and '_', starting with a letter";
        }
        if (SEND_TO.equals(action) || REMOVE_WORKER.equals(action)) {
            if (blank(worker)) return "name the worker";
            String w = worker.strip();
            if (!names.contains(w) && !CHAT_ID.matcher(w).matches()) {
                return "the worker '" + w + "' is neither a name an addWorker action gives nor a conversation's id";
            }
        }
        return null;
    }

    private static void putIfSet(Map<String, Object> m, String key, String value) {
        if (!blank(value)) m.put(key, value);
    }

    static String text(Object o) {
        return o == null ? "" : o.toString();
    }

    static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
