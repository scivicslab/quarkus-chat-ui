package com.scivicslab.chatui.core.actor;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which rows can run ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}), and the reason for one that cannot. */
class WorkflowRowTest {

    private static void refused(String reason, WorkflowRow... rows) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> WorkflowRow.check(List.of(rows)));
        System.out.println(e.getMessage());
        assertTrue(e.getMessage().contains(reason), e.getMessage());
    }

    @Test
    void rowsThatCanRun() {
        assertDoesNotThrow(() -> WorkflowRow.check(List.of(
                new WorkflowRow("addWorker", "w1", "", "", "", ""),
                new WorkflowRow("sendTo", "w1", "", "", "hi", "3"),
                new WorkflowRow("sendTo", "52", "", "", "hi", ""),
                new WorkflowRow("sendTo", "chat-52", "", "", "hi", "end"),
                new WorkflowRow("removeWorker", "project1/chat-52", "", "", "", "1"),
                WorkflowRow.send("hello"))));
    }

    @Test
    void rowsThatCannotRunSayWhich() {
        refused("no row", new WorkflowRow[0]);
        refused("row 1: unknown action 'shout'", new WorkflowRow("shout", "", "", "", "x", ""));
        refused("row 2: the prompt is empty", WorkflowRow.send("a"), WorkflowRow.send(" "));
        refused("row 1: the prompt is empty", new WorkflowRow("sendTo", "52", "", "", "", ""));
        refused("row 1: give the worker a name", new WorkflowRow("addWorker", "1w", "", "", "", ""));
        refused("row 1: name the worker", new WorkflowRow("removeWorker", "", "", "", "", ""));
        refused("neither a name an addWorker action gives", new WorkflowRow("sendTo", "w 2", "", "", "x", ""));
        refused("row 1: next row 3 is not between 1 and 2", new WorkflowRow("send", "", "", "", "x", "3"), WorkflowRow.send("b"));
        refused("row 1: next is a row number", new WorkflowRow("send", "", "", "", "x", "later"));
        refused("may not start with 'jexl:'", WorkflowRow.send("jexl:1+1"));
        refused("may not start with 'jexl:'", new WorkflowRow("addWorker", "w1", "jexl:x", "", "", ""));
        refused("row 1 has no action", new WorkflowRow(List.of(), ""));
        refused("row 2, action 2: name the worker", WorkflowRow.send("a"),
                new WorkflowRow(List.of(WorkflowAction.send("b"), new WorkflowAction("sendTo", "", "", "", "c")), ""));
    }

    @Test
    void aWorkerAddedInOneRowCanBeNamedInAnother() {
        assertDoesNotThrow(() -> WorkflowRow.check(List.of(
                new WorkflowRow(List.of(new WorkflowAction("addWorker", "w1", "", "", ""),
                        new WorkflowAction("sendTo", "w1", "", "", "hi")), ""),
                new WorkflowRow("removeWorker", "w1", "", "", "", ""))));
    }
}
