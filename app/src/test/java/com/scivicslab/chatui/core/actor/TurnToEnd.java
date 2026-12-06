package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.action.ActionResult;
import com.scivicslab.turingworkflow.workflow.Interpreter;

import java.util.concurrent.CompletableFuture;

/**
 * Test helper: runs an interpreter's workflow with {@code runUntilEndThen}, which is how the product runs a turn, and
 * waits for the end the workflow tells. The model call answers later (a message to the conversation's actor), so the
 * blocking {@code runUntilEnd} cannot take its answer. Call it from {@code tellNow}, which does not occupy the
 * actor's mailbox, so the answer is taken while this waits.
 */
final class TurnToEnd {

    private TurnToEnd() {
    }

    /** Runs {@code interpreter} until its workflow ends and returns how it ended. */
    static ActionResult run(Interpreter interpreter) {
        CompletableFuture<ActionResult> end = new CompletableFuture<>();
        interpreter.runUntilEndThen(end::complete);
        return end.join();
    }
}
