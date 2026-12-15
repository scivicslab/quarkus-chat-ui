package com.scivicslab.chatui.promptlist;

import com.scivicslab.chatui.core.actor.WorkflowAction;
import com.scivicslab.chatui.core.actor.WorkflowStep;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The YAML a list of Workflow rows is exported as and imported from: {@code steps:} and a list of mappings
 * (WorkflowRowsWithActionsAndSuccessTarget_261215_oo01); a file of the earlier {@code rows:} or {@code prompts:} form still reads.
 */
class PromptListYamlTest {

    @Test
    void rowsComeBackUnchangedThroughYaml() {
        List<WorkflowStep> rows = List.of(
                new WorkflowStep("addWorker", "w1", "openai-compat:gemma", "", "", ""),
                new WorkflowStep("sendTo", "w1", "", "", "Line one\nline two: with a colon\n  indented", "4"),
                WorkflowStep.send("計画を立てて"),
                new WorkflowStep("removeWorker", "w1", "", "", "", "end"),
                new WorkflowStep(List.of(WorkflowAction.send("one"), new WorkflowAction("sendTo", "w1", "", "", "two")), "2"));
        String yaml = PromptListYaml.toYaml(rows);
        System.out.println(yaml);
        assertTrue(yaml.startsWith("steps:"), yaml);
        assertEquals(rows, PromptListYaml.fromYaml(yaml));
    }

    @Test
    void aFileOfTheEarlierFormIsReadAsRowsThatSendItsPrompts() {
        assertEquals(List.of(WorkflowStep.send("a"), WorkflowStep.send("b c"), WorkflowStep.send("multi\nline\n")),
                PromptListYaml.fromYaml("prompts:\n  - a\n  - \"b c\"\n  - |\n    multi\n    line\n"));
    }

    @Test
    void aRowSavedWithItsActionInTheRowReadsAsARowOfThatAction() {
        assertEquals(List.of(new WorkflowStep("sendTo", "w1", "", "", "hi", "end")),
                PromptListYaml.fromYaml("rows:\n  - action: sendTo\n    worker: w1\n    prompt: hi\n    next: end\n"));
    }

    @Test
    void aRowWithNoActionSends() {
        assertEquals(List.of(WorkflowStep.send("hi")), PromptListYaml.fromYaml("rows:\n  - prompt: hi\n"));
    }

    @Test
    void textThatIsNotAListOfRowsIsRefusedWithAReason() {
        for (String bad : new String[] {"", "just text", "steps: hello", "rows: hello", "rows:\n  - [a]", "other: [a]", "rows: [a"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> PromptListYaml.fromYaml(bad));
            System.out.println(bad.replace('\n', '/') + " -> " + e.getMessage());
        }
    }
}
