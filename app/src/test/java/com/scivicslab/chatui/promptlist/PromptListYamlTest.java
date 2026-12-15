package com.scivicslab.chatui.promptlist;

import com.scivicslab.chatui.core.actor.WorkflowAction;
import com.scivicslab.chatui.core.actor.WorkflowRow;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The YAML a list of Workflow rows is exported as and imported from: {@code rows:} and a list of mappings
 * (WorkflowRowsWithActionsAndSuccessTarget_261215_oo01); a file of the earlier {@code prompts:} form still reads.
 */
class PromptListYamlTest {

    @Test
    void rowsComeBackUnchangedThroughYaml() {
        List<WorkflowRow> rows = List.of(
                new WorkflowRow("addWorker", "w1", "openai-compat:gemma", "", "", ""),
                new WorkflowRow("sendTo", "w1", "", "", "Line one\nline two: with a colon\n  indented", "4"),
                WorkflowRow.send("計画を立てて"),
                new WorkflowRow("removeWorker", "w1", "", "", "", "end"),
                new WorkflowRow(List.of(WorkflowAction.send("one"), new WorkflowAction("sendTo", "w1", "", "", "two")), "2"));
        String yaml = PromptListYaml.toYaml(rows);
        System.out.println(yaml);
        assertTrue(yaml.startsWith("rows:"), yaml);
        assertEquals(rows, PromptListYaml.fromYaml(yaml));
    }

    @Test
    void aFileOfTheEarlierFormIsReadAsRowsThatSendItsPrompts() {
        assertEquals(List.of(WorkflowRow.send("a"), WorkflowRow.send("b c"), WorkflowRow.send("multi\nline\n")),
                PromptListYaml.fromYaml("prompts:\n  - a\n  - \"b c\"\n  - |\n    multi\n    line\n"));
    }

    @Test
    void aRowSavedWithItsActionInTheRowReadsAsARowOfThatAction() {
        assertEquals(List.of(new WorkflowRow("sendTo", "w1", "", "", "hi", "end")),
                PromptListYaml.fromYaml("rows:\n  - action: sendTo\n    worker: w1\n    prompt: hi\n    next: end\n"));
    }

    @Test
    void aRowWithNoActionSends() {
        assertEquals(List.of(WorkflowRow.send("hi")), PromptListYaml.fromYaml("rows:\n  - prompt: hi\n"));
    }

    @Test
    void textThatIsNotAListOfRowsIsRefusedWithAReason() {
        for (String bad : new String[] {"", "just text", "rows: hello", "rows:\n  - [a]", "other: [a]", "rows: [a"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> PromptListYaml.fromYaml(bad));
            System.out.println(bad.replace('\n', '/') + " -> " + e.getMessage());
        }
    }
}
