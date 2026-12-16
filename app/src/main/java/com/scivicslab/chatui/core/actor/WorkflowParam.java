package com.scivicslab.chatui.core.actor;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A value a Workflow list asks for when it is run ({@code WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01}):
 * a prompt or a path of the list holds it as {@code {{name}}}.
 *
 * @param name         what the list calls it: letters, digits and '_', starting with a letter; not {@code item}
 * @param description  what to enter, shown beside the input
 * @param defaultValue the value the input starts with
 */
public record WorkflowParam(String name, String description, String defaultValue) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");

    public WorkflowParam {
        name = name == null ? "" : name.strip();
        description = description == null ? "" : description;
        defaultValue = defaultValue == null ? "" : defaultValue;
    }

    /** @return why {@code name} cannot name a parameter, or {@code null} when it can */
    public static String nameProblem(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            return "a parameter's name is letters, digits and '_', starting with a letter, not '" + name + "'";
        }
        if (WorkflowAction.ITEM.equals(name)) return "'item' is what nextItem takes and cannot name a parameter";
        return null;
    }

    /**
     * @param meta what the list says of the parameter: a mapping with {@code description} and {@code default}, or
     *             nothing
     * @return the parameter
     * @throws IllegalArgumentException when the name cannot name a parameter
     */
    public static WorkflowParam of(String name, Object meta) {
        String why = nameProblem(name == null ? null : name.strip());
        if (why != null) throw new IllegalArgumentException(why);
        if (!(meta instanceof Map<?, ?> m)) return new WorkflowParam(name, "", "");
        return new WorkflowParam(name, WorkflowAction.text(m.get("description")), WorkflowAction.text(m.get("default")));
    }

    /** @return {@code description} and {@code default}, each only when set */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        if (!description.isBlank()) m.put("description", description);
        if (!defaultValue.isEmpty()) m.put("default", defaultValue);
        return m;
    }
}
