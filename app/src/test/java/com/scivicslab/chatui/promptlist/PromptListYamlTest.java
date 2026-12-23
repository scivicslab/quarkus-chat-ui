package com.scivicslab.chatui.promptlist;

import com.scivicslab.chatui.core.actor.WorkflowAction;
import com.scivicslab.chatui.core.actor.WorkflowList;
import com.scivicslab.chatui.core.actor.WorkflowParam;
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

    /** WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01. */
    @Test
    void aListWithParamsAndFailureTargetsComesBackUnchangedThroughYaml() {
        WorkflowList list = new WorkflowList(
                List.of(new WorkflowParam("target", "調べるデータファイル", ""), new WorkflowParam("dir", "where: to put it", "/tmp/x")),
                List.of(new WorkflowStep(List.of(WorkflowAction.readList("{{dir}}/refs.txt")), ""),
                        new WorkflowStep(List.of(WorkflowAction.nextItem()), "", "4"),
                        new WorkflowStep(List.of(WorkflowAction.send("{{item}} を読み、\n{{target}} を要約")), "2"),
                        new WorkflowStep(List.of(WorkflowAction.check("COMPLETE")), "end", "1")));
        String yaml = PromptListYaml.toYaml(list);
        System.out.println(yaml);
        assertTrue(yaml.startsWith("params:"), yaml);
        assertTrue(yaml.contains("onFailure: '4'") || yaml.contains("onFailure: \"4\""), yaml);
        assertEquals(list, PromptListYaml.listFromYaml(yaml));
    }

    /** The form the file of a list is written in by hand. */
    @Test
    void aHandWrittenFileWithParamsReads() {
        WorkflowList list = PromptListYaml.listFromYaml("""
                params:
                  target: {description: "what to survey"}
                  dir:    {description: "where", default: /tmp/x}
                  bare:
                steps:
                  - actions: [{action: readList, path: "{{dir}}/refs.txt"}]
                  - actions: [{action: nextItem}]
                    onFailure: "4"
                  - actions:
                      - action: send
                        prompt: |
                          Read {{item}}.
                    next: "2"
                  - actions: [{action: check, expect: COMPLETE}]
                    onFailure: 1
                """);
        assertEquals(List.of(new WorkflowParam("target", "what to survey", ""), new WorkflowParam("dir", "where", "/tmp/x"),
                new WorkflowParam("bare", "", "")), list.params());
        assertEquals(List.of(new WorkflowStep(List.of(WorkflowAction.readList("{{dir}}/refs.txt")), ""),
                new WorkflowStep(List.of(WorkflowAction.nextItem()), "", "4"),
                new WorkflowStep(List.of(WorkflowAction.send("Read {{item}}.\n")), "2"),
                new WorkflowStep(List.of(WorkflowAction.check("COMPLETE")), "", "1")), list.steps());
        // A list without params has none, and params that are not a mapping of names are refused.
        assertEquals(List.of(), PromptListYaml.listFromYaml("steps:\n  - prompt: hi\n").params());
        assertThrows(IllegalArgumentException.class, () -> PromptListYaml.listFromYaml("params: [a]\nsteps:\n  - prompt: hi\n"));
        assertThrows(IllegalArgumentException.class, () -> PromptListYaml.listFromYaml("params: {item: {}}\nsteps:\n  - prompt: hi\n"));
    }

    /** ImageReviewLoop_261223_oo01. */
    @Test
    void aReplysNameASentImageAndALimitComeBackUnchangedThroughYaml() {
        List<WorkflowStep> rows = List.of(
                new WorkflowStep(List.of(WorkflowAction.limit("5"), WorkflowAction.send("write", "", "p")), "2", "end"),
                new WorkflowStep(List.of(WorkflowAction.send("judge", "{{a}}", "")), "", "end"));
        String yaml = PromptListYaml.toYaml(rows);
        System.out.println(yaml);
        assertTrue(yaml.contains("count:"), yaml);
        assertEquals(rows, PromptListYaml.fromYaml(yaml));
        // Written by hand, the count is a number.
        assertEquals(List.of(new WorkflowStep(List.of(WorkflowAction.limit("5")), "")),
                PromptListYaml.fromYaml("steps:\n  - actions: [{action: limit, count: 5}]\n"));
    }
}
