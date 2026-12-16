package com.scivicslab.chatui.core.actor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the right-pane Workflow holds, saves and exports: the values it asks for when it is run, and its steps
 * ({@code WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01}).
 *
 * @param params the values to ask for, in the order written; none for a list of steps alone
 * @param steps  the steps, in order
 */
public record WorkflowList(List<WorkflowParam> params, List<WorkflowStep> steps) {

    public WorkflowList {
        params = params == null ? List.of() : List.copyOf(params);
        steps = steps == null ? List.of() : List.copyOf(steps);
    }

    /** @return a list of steps that asks for nothing */
    public static WorkflowList of(List<WorkflowStep> steps) {
        return new WorkflowList(List.of(), steps);
    }

    /**
     * @param raw the {@code params} of a file or a request: a mapping from each name to its {@code description} and
     *            {@code default}, or nothing
     * @return the parameters, in the mapping's order
     * @throws IllegalArgumentException when it is not a mapping, or a name cannot name a parameter
     */
    public static List<WorkflowParam> paramsOf(Object raw) {
        if (raw == null) return List.of();
        if (!(raw instanceof Map<?, ?> map)) throw new IllegalArgumentException("'params' must be a mapping of names");
        List<WorkflowParam> out = new ArrayList<>();
        map.forEach((name, meta) -> out.add(WorkflowParam.of(String.valueOf(name), meta)));
        return out;
    }

    /** @return the parameters as a mapping from each name to its {@code description} and {@code default} */
    public Map<String, Object> paramsMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        for (WorkflowParam p : params) m.put(p.name(), p.toMap());
        return m;
    }

    /** @return the list as a mapping: {@code params} when there are any, then {@code steps} */
    public Map<String, Object> toMap() {
        Map<String, Object> doc = new LinkedHashMap<>();
        if (!params.isEmpty()) doc.put("params", paramsMap());
        doc.put("steps", steps.stream().map(WorkflowStep::toMap).toList());
        return doc;
    }
}
