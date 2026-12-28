package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.core.iolog.IoLogStore;
import com.scivicslab.turingworkflow.workflow.IIActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

import org.json.JSONObject;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Writes a reminder decision where a person can find it: the conversation's log, and the record of the turn it is
 * about, as a step of its own that is not mistaken for the answer
 * ({@code ReminderDecidedAtTheEndOfTheTurn_261114_oo01}). The turn writes the decisions that need no model, the
 * timekeeper those that do; a decision written after the next turn has begun still goes to the turn it is about.
 */
final class ReminderDecisionLog {

    private static final Logger LOG = Logger.getLogger(ReminderDecisionLog.class.getName());

    private final IIActorSystem system;
    private final String conversation;
    private final IoLogStore ioLog;

    /**
     * @param system       where the conversation's log actor is, or {@code null}
     * @param conversation the conversation's qualified name
     * @param ioLog        the I/O log, or {@code null} when none is kept
     */
    ReminderDecisionLog(IIActorSystem system, String conversation, IoLogStore ioLog) {
        this.system = system;
        this.conversation = conversation;
        this.ioLog = ioLog;
    }

    /**
     * @param source   who decided
     * @param at       the turn and step the decision is recorded under
     * @param decision what was decided, as one line
     * @param prompt   the question put to the model, or {@code null} when none was
     * @param reply    the model and its reply, or {@code null} when there is none
     */
    void write(String source, PromiseCheck.TurnStep at, String decision, String prompt,
               HelperModels.Answer reply) {
        try {
            IIActorRef<?> log = system == null ? null : system.getIIActor(conversation + ".log");
            if (log != null) {
                log.callByActionName("add", new JSONObject().put("source", source).put("type", "INFO")
                        .put("data", "turn" + at.turn() + ": reminder decision: " + decision).toString());
            }
        } catch (Exception e) {
            LOG.log(Level.WARNING, conversation + ": the reminder decision could not be put in the log", e);
        }
        if (ioLog == null || at.session() < 0) return;
        try {
            ioLog.record(at.session(), "agent", "turn" + at.turn() + "/step" + at.step() + "/tool",
                    "TOOL: reminder_decision\nINPUT:\n" + (prompt == null ? "(no model call)" : prompt)
                            + "\nOBSERVATION:\n" + (reply == null ? "" : "MODEL: " + reply.model() + "\nMODEL REPLY: "
                            + reply.text() + "\n")
                            + "DECISION: " + decision);
        } catch (Exception e) {
            LOG.log(Level.WARNING, conversation + ": I/O log reminder decision record failed", e);
        }
    }
}
