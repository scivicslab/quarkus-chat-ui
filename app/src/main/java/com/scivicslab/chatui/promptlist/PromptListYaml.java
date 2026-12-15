package com.scivicslab.chatui.promptlist;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The file form of a prompt list, for Export and Import in the Workflow tab: a YAML mapping with one key,
 * {@code prompts}, whose value is a list of strings (OneH2PerPortAndPromptListSaveLoad_261215_oo01).
 */
public final class PromptListYaml {

    private PromptListYaml() {
    }

    /** @return the YAML of the list; a prompt of several lines is written as a block scalar */
    public static String toYaml(List<String> prompts) {
        DumperOptions o = new DumperOptions();
        o.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        o.setDefaultScalarStyle(DumperOptions.ScalarStyle.PLAIN);
        o.setAllowUnicode(true);
        o.setWidth(Integer.MAX_VALUE);
        o.setIndicatorIndent(2);
        o.setIndentWithIndicator(true);
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("prompts", new ArrayList<>(prompts));
        return new Yaml(o).dump(doc);
    }

    /**
     * @return the prompts of the file, in order
     * @throws IllegalArgumentException when the text is not YAML, or not a mapping whose {@code prompts} is a list of
     *                                  strings; the message says which
     */
    public static List<String> fromYaml(String text) {
        Object doc;
        try {
            doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(text == null ? "" : text);
        } catch (YAMLException e) {
            throw new IllegalArgumentException("not YAML: " + e.getMessage().lines().findFirst().orElse(""));
        }
        if (!(doc instanceof Map<?, ?> map) || !map.containsKey("prompts")) {
            throw new IllegalArgumentException("expected a mapping with the key 'prompts'");
        }
        if (!(map.get("prompts") instanceof List<?> items)) {
            throw new IllegalArgumentException("'prompts' must be a list");
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            Object item = items.get(i);
            if (item instanceof Map<?, ?> || item instanceof List<?> || item == null) {
                throw new IllegalArgumentException("prompt " + (i + 1) + " is not text");
            }
            out.add(String.valueOf(item));
        }
        return out;
    }
}
