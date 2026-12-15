package com.scivicslab.chatui.promptlist;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import com.scivicslab.chatui.core.actor.WorkflowRow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The file form of a list of Workflow rows, for Export and Import in the Workflow tab: a YAML mapping with one key,
 * {@code rows}, whose value is a list of mappings holding each row's values
 * (OneH2PerPortAndPromptListSaveLoad_261215_oo01, WorkflowRowsWithActionsAndSuccessTarget_261215_oo01). A file of the
 * earlier form, {@code prompts} with a list of strings, is read as rows that send those prompts.
 */
public final class PromptListYaml {

    private PromptListYaml() {
    }

    /** @return the YAML of the rows; a prompt of several lines is written as a block scalar */
    public static String toYaml(List<WorkflowRow> rows) {
        DumperOptions o = new DumperOptions();
        o.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        o.setDefaultScalarStyle(DumperOptions.ScalarStyle.PLAIN);
        o.setAllowUnicode(true);
        o.setWidth(Integer.MAX_VALUE);
        o.setIndicatorIndent(2);
        o.setIndentWithIndicator(true);
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("rows", rows.stream().map(WorkflowRow::toMap).toList());
        return new Yaml(o).dump(doc);
    }

    /**
     * @return the rows of the file, in order
     * @throws IllegalArgumentException when the text is not YAML, or not a mapping whose {@code rows} is a list of
     *                                  mappings or whose {@code prompts} is a list of strings; the message says which
     */
    public static List<WorkflowRow> fromYaml(String text) {
        Object doc;
        try {
            doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(text == null ? "" : text);
        } catch (YAMLException e) {
            throw new IllegalArgumentException("not YAML: " + e.getMessage().lines().findFirst().orElse(""));
        }
        if (!(doc instanceof Map<?, ?> map) || !(map.containsKey("rows") || map.containsKey("prompts"))) {
            throw new IllegalArgumentException("expected a mapping with the key 'rows'");
        }
        String key = map.containsKey("rows") ? "rows" : "prompts";
        if (!(map.get(key) instanceof List<?> items)) {
            throw new IllegalArgumentException("'" + key + "' must be a list");
        }
        List<WorkflowRow> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            out.add(rowOf(items.get(i), i + 1));
        }
        return out;
    }

    /**
     * @return the row an item of a saved or imported list stands for: a mapping holds a row's values, a plain value is
     *         a prompt to send, as lists were kept before rows had actions
     * @throws IllegalArgumentException when the item is neither
     */
    public static WorkflowRow rowOf(Object item, int n) {
        if (item instanceof Map<?, ?> m) return WorkflowRow.fromMap(m);
        if (item instanceof List<?> || item == null) throw new IllegalArgumentException("row " + n + " is not a row");
        return WorkflowRow.send(String.valueOf(item));
    }
}
