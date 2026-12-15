package com.scivicslab.chatui.promptlist;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The YAML a prompt list is exported as and imported from: {@code prompts:} and a list of strings. */
class PromptListYamlTest {

    @Test
    void aListComesBackUnchangedThroughYaml() {
        List<String> prompts = List.of("計画を立てて", "Line one\nline two: with a colon\n  indented", "- dash", "#hash");
        String yaml = PromptListYaml.toYaml(prompts);
        System.out.println(yaml);
        assertTrue(yaml.startsWith("prompts:"), yaml);
        assertEquals(prompts, PromptListYaml.fromYaml(yaml));
    }

    @Test
    void aHandWrittenFileIsRead() {
        assertEquals(List.of("a", "b c", "multi\nline\n"),
                PromptListYaml.fromYaml("prompts:\n  - a\n  - \"b c\"\n  - |\n    multi\n    line\n"));
    }

    @Test
    void textThatIsNotAPromptListIsRefusedWithAReason() {
        for (String bad : new String[] {"", "just text", "prompts: hello", "prompts:\n  - {a: 1}", "other: [a]",
                "prompts: [a"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> PromptListYaml.fromYaml(bad));
            System.out.println(bad.replace('\n', '/') + " -> " + e.getMessage());
        }
    }
}
