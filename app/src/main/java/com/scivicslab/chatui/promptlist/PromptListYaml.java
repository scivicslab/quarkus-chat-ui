package com.scivicslab.chatui.promptlist;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import com.scivicslab.chatui.core.actor.WorkflowList;
import com.scivicslab.chatui.core.actor.WorkflowStep;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The file form of a list of Workflow steps, for Export and Import in the Workflow tab: a YAML mapping with one key,
 * {@code steps}, whose value is a list of mappings holding each step's values
 * (OneH2PerPortAndPromptListSaveLoad_261215_oo01, WorkflowRowsWithActionsAndSuccessTarget_261215_oo01). A file of the
 * earlier form, {@code prompts} with a list of strings, is read as steps that send those prompts. A list that asks for
 * values when it is run has a second key before it, {@code params}, a mapping from each name to its
 * {@code description} and {@code default} (WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01).
 */
public final class PromptListYaml {

    private PromptListYaml() {
    }

    /** @return the YAML of the steps; a prompt of several lines is written as a block scalar */
    public static String toYaml(List<WorkflowStep> rows) {
        return toYaml(WorkflowList.of(rows));
    }

    /** @return the YAML of the list: its {@code params} when it has any, then its {@code steps} */
    public static String toYaml(WorkflowList list) {
        DumperOptions o = new DumperOptions();
        o.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        o.setDefaultScalarStyle(DumperOptions.ScalarStyle.PLAIN);
        o.setAllowUnicode(true);
        o.setWidth(Integer.MAX_VALUE);
        o.setIndicatorIndent(2);
        o.setIndentWithIndicator(true);
        return new Yaml(o).dump(list.toMap());
    }

    /**
     * @return the steps of the file, in order
     * @throws IllegalArgumentException when the text is not YAML, or not a mapping whose {@code steps} (or {@code rows}) is a list of
     *                                  mappings or whose {@code prompts} is a list of strings; the message says which
     */
    public static List<WorkflowStep> fromYaml(String text) {
        return listFromYaml(text).steps();
    }

    /**
     * @return the list of the file: its steps, and the values it asks for when it has {@code params}
     * @throws IllegalArgumentException as {@link #fromYaml}, and when {@code params} is not a mapping of names
     */
    public static WorkflowList listFromYaml(String text) {
        Object doc;
        try {
            doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(text == null ? "" : text);
        } catch (YAMLException e) {
            throw new IllegalArgumentException("not YAML: " + e.getMessage().lines().findFirst().orElse(""));
        }
        if (!(doc instanceof Map<?, ?> map) || !(map.containsKey("steps") || map.containsKey("rows") || map.containsKey("prompts"))) {
            throw new IllegalArgumentException("expected a mapping with the key 'steps'");
        }
        // 'rows' and 'prompts' are the keys of lists saved before steps had their name.
        String key = map.containsKey("steps") ? "steps" : map.containsKey("rows") ? "rows" : "prompts";
        if (!(map.get(key) instanceof List<?> items)) {
            throw new IllegalArgumentException("'" + key + "' must be a list");
        }
        List<WorkflowStep> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            out.add(rowOf(items.get(i), i + 1));
        }
        return new WorkflowList(WorkflowList.paramsOf(map.get("params")), out);
    }

    /**
     * @return the step an item of a saved or imported list stands for: a mapping holds a step's values, a plain value is
     *         a prompt to send, as lists were kept before steps had actions
     * @throws IllegalArgumentException when the item is neither
     */
    public static WorkflowStep rowOf(Object item, int n) {
        if (item instanceof Map<?, ?> m) return WorkflowStep.fromMap(m);
        if (item instanceof List<?> || item == null) throw new IllegalArgumentException("step " + n + " is not a step");
        return WorkflowStep.send(String.valueOf(item));
    }
}
