package com.scivicslab.chatui.core.actor;

import com.scivicslab.pojoactor.action.ActionResult;
import com.scivicslab.turingworkflow.workflow.Interpreter;

/**
 * Test helper: runs an interpreter's workflow with the blocking {@code runUntilEnd}, which is how the product runs a
 * turn. The model call is waited for on the calling virtual thread. Call it from {@code tellNow}, which does not
 * occupy the actor's mailbox.
 */
final class TurnToEnd {

    private TurnToEnd() {
    }

    /** Runs {@code interpreter} until its workflow ends and returns how it ended. */
    static ActionResult run(Interpreter interpreter) {
        return interpreter.runUntilEnd();
    }
}
