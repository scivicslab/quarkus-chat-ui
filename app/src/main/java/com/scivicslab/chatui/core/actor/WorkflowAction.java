package com.scivicslab.chatui.core.actor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One action of a Workflow step ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}): what to do, with its
 * arguments. A step runs its actions in order, as one state of a Turing workflow.
 *
 * <p>{@code WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01} added three actions that let a step branch and
 * loop: {@code check} succeeds when the latest reply begins with a word, {@code readList} takes the lines of a file as
 * the list to work through, and {@code nextItem} takes the next line of that list as {@code {{item}}}. A prompt and a
 * path may hold {@code {{name}}}: a value given when the run starts, or {@code {{item}}}.</p>
 *
 * @param action   one of {@link #ACTIONS}
 * @param worker   for {@code addWorker} the name the later actions call the new worker by; for {@code sendTo} and
 *                 {@code removeWorker} such a name, or a conversation's id
 * @param provider for {@code addWorker}: the provider, blank for {@code create_chat}'s default
 * @param model    for {@code addWorker}: the model, blank for the provider's default
 * @param prompt   for {@code send} and {@code sendTo}: what to send, as typed
 * @param expect   for {@code check}: the word the latest reply must begin with
 * @param path     for {@code readList}: the file whose lines are the list; for {@code image}: the name of the graph
 *                 template, a file {@code <name>.json} of the graphs directory
 * @param image    for {@code image}: the input image's path, for a graph that takes one; for {@code send} and
 *                 {@code sendTo}: the path of an image sent with the prompt, blank for none
 *                 ({@code ImageReviewLoop_261223_oo01}); may hold {@code {{name}}}
 * @param into     for {@code image}: the name the made image's path is kept under, which later actions hold as
 *                 {@code {{name}}} ({@code ImageBackendComfyUi_261223_oo01}); for {@code send} and {@code sendTo}: the
 *                 name the reply is kept under, blank for only as the latest reply
 * @param count    for {@code limit}: how many times a run may come to the action before it fails, which bounds a loop
 */
public record WorkflowAction(String action, String worker, String provider, String model, String prompt, String expect,
                             String path, String image, String into, String count) {

    public static final String SEND = "send";
    public static final String SEND_TO = "sendTo";
    public static final String ADD_WORKER = "addWorker";
    public static final String REMOVE_WORKER = "removeWorker";
    public static final String CHECK = "check";
    public static final String READ_LIST = "readList";
    public static final String NEXT_ITEM = "nextItem";
    public static final String IMAGE = "image";
    public static final String LIMIT = "limit";
    public static final List<String> ACTIONS =
            List.of(SEND, SEND_TO, ADD_WORKER, REMOVE_WORKER, CHECK, READ_LIST, NEXT_ITEM, IMAGE, LIMIT);

    /** What {@code {{item}}} names: the line {@code nextItem} took. */
    public static final String ITEM = "item";

    /** {@code {{name}}} in a prompt or a path. */
    static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([A-Za-z][A-Za-z0-9_]*)\\}\\}");

    /** A name {@code addWorker} gives: it is also a key of the runner's state, and never looks like an id. */
    private static final Pattern WORKER_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    /** A graph template's name: a file of the graphs directory without {@code .json}, never a path. */
    private static final Pattern GRAPH_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*");
    /** How many times a loop may go round: a whole number of 1 or more. */
    private static final Pattern COUNT = Pattern.compile("0*[1-9][0-9]{0,8}");
    /** A conversation's id: {@code 52}, {@code chat-52} or {@code project1/chat-52}. */
    private static final Pattern CHAT_ID = Pattern.compile("([A-Za-z0-9_.-]+/)?(chat-)?[A-Za-z0-9_-]+");

    /** An action of the four kinds that have neither {@code expect} nor {@code path}. */
    public WorkflowAction(String action, String worker, String provider, String model, String prompt) {
        this(action, worker, provider, model, prompt, "", "");
    }

    /** An action with none of {@code image}, {@code into} and {@code count}. */
    public WorkflowAction(String action, String worker, String provider, String model, String prompt, String expect,
                          String path) {
        this(action, worker, provider, model, prompt, expect, path, "", "", "");
    }

    /** @return an action that sends {@code prompt} to the conversation itself */
    public static WorkflowAction send(String prompt) {
        return new WorkflowAction(SEND, "", "", "", prompt);
    }

    /**
     * @return an action that sends {@code prompt} to the conversation itself with the image at the path {@code image}
     *         (blank for none), and keeps the reply under {@code into} (blank for only as the latest reply)
     */
    public static WorkflowAction send(String prompt, String image, String into) {
        return new WorkflowAction(SEND, "", "", "", prompt, "", "", image, into, "");
    }

    /** @return an action that succeeds the first {@code count} times a run comes to it, then fails */
    public static WorkflowAction limit(String count) {
        return new WorkflowAction(LIMIT, "", "", "", "", "", "", "", "", count);
    }

    /** @return an action that succeeds when the latest reply begins with {@code expect} */
    public static WorkflowAction check(String expect) {
        return new WorkflowAction(CHECK, "", "", "", "", expect, "");
    }

    /** @return an action that takes the lines of the file at {@code path} as the list to work through */
    public static WorkflowAction readList(String path) {
        return new WorkflowAction(READ_LIST, "", "", "", "", "", path);
    }

    /** @return an action that takes the next line of the list as {@code {{item}}}, failing when none is left */
    public static WorkflowAction nextItem() {
        return new WorkflowAction(NEXT_ITEM, "", "", "", "", "", "");
    }

    /**
     * @return an action that makes an image with the graph template {@code graph} on the image backend, and keeps the
     *         path of the image under {@code into}
     */
    public static WorkflowAction image(String graph, String prompt, String image, String into) {
        return new WorkflowAction(IMAGE, "", "", "", prompt, "", graph, image, into, "");
    }

    /** @return the action a map from JSON or YAML holds; a missing action is {@code send}, every other value is text */
    public static WorkflowAction fromMap(Map<?, ?> m) {
        String action = text(m.get("action"));
        return new WorkflowAction(action.isBlank() ? SEND : action, text(m.get("worker")), text(m.get("provider")),
                text(m.get("model")), text(m.get("prompt")), text(m.get("expect")), text(m.get("path")),
                text(m.get("image")), text(m.get("into")), text(m.get("count")));
    }

    /** @return the action as a map holding only the values it uses, in a fixed order, for YAML */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", action);
        putIfSet(m, "worker", worker);
        putIfSet(m, "provider", provider);
        putIfSet(m, "model", model);
        putIfSet(m, "prompt", prompt);
        putIfSet(m, "expect", expect);
        putIfSet(m, "path", path);
        putIfSet(m, "image", image);
        putIfSet(m, "into", into);
        putIfSet(m, "count", count);
        return m;
    }

    /**
     * @param names  the names the {@code addWorker} actions of the whole list give
     * @param params the names of the values given when the run starts, and those the actions keep under {@code into}
     * @return why this action cannot run, or {@code null} when it can
     */
    String problem(Set<String> names, Set<String> params) {
        if (!ACTIONS.contains(action)) return "unknown action '" + action + "'; choose one of " + String.join(", ", ACTIONS);
        for (String v : new String[] {worker, provider, model, prompt, expect, path, image, into, count}) {
            if (v != null && v.startsWith("jexl:")) return "a value may not start with 'jexl:'";
        }
        if (sends()) {
            if (blank(prompt)) return "the prompt is empty";
            if (!blank(into) && !names(into)) {
                return "name the variable the reply is kept under: letters, digits and '_', starting with a letter";
            }
        }
        if (LIMIT.equals(action) && (count == null || !COUNT.matcher(count.strip()).matches())) {
            return "give how many times a run may come here, a whole number of 1 or more";
        }
        if (CHECK.equals(action) && blank(expect)) return "say what the reply must begin with";
        if (READ_LIST.equals(action) && blank(path)) return "give the path of the file to read";
        if (IMAGE.equals(action)) {
            if (blank(path) || !GRAPH_NAME.matcher(path.strip()).matches()) {
                return "give the graph template's name, such as flux-schnell";
            }
            if (blank(into) || !names(into)) {
                return "name the variable the image's path is kept under: letters, digits and '_', starting with a letter";
            }
        }
        for (String text : templates()) {
            for (String name : placeholders(text)) {
                if (!ITEM.equals(name) && !params.contains(name)) {
                    return "{{" + name + "}} is neither a parameter of the list nor {{item}}, nor a name an action keeps its result under";
                }
            }
        }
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

    /** @return whether this action sends a prompt and gets a reply */
    boolean sends() {
        return SEND.equals(action) || SEND_TO.equals(action);
    }

    /** @return whether {@code into} can name a value; {@code item} is what {@code nextItem} takes */
    private static boolean names(String into) {
        return WORKER_NAME.matcher(into.strip()).matches() && !ITEM.equals(into.strip());
    }

    /** @return the one value of this action that may hold {@code {{name}}}: the prompt it sends or the path it reads; else "" */
    String template() {
        if (sends() || IMAGE.equals(action)) return prompt == null ? "" : prompt;
        if (READ_LIST.equals(action)) return path == null ? "" : path.strip();
        return "";
    }

    /** @return the values of this action that may hold {@code {{name}}}: {@link #template()}, and the image's path */
    List<String> templates() {
        if (sends() || IMAGE.equals(action)) return List.of(template(), image == null ? "" : image.strip());
        return List.of(template());
    }

    /** @return the names in the {@code {{name}}} of {@code text}, in order, each once */
    static List<String> placeholders(String text) {
        List<String> out = new java.util.ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(text == null ? "" : text);
        while (m.find()) {
            if (!out.contains(m.group(1))) out.add(m.group(1));
        }
        return out;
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
