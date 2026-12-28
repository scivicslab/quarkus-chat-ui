package com.scivicslab.chatui.core.actor;

/**
 * One finished answer handed to the conversation's timekeeper, which finds out whether it promises a later report
 * ({@code ReminderDecidedAtTheEndOfTheTurn_261114_oo01}). The turn that wrote the answer does not wait for the outcome,
 * so everything the check needs, and everything its record needs, is in here.
 *
 * @param prompt     the question for the model
 * @param answerText the answer the question is about; a promise must be quoted from it
 * @param requestId  the request the answer was given to, or {@code null} for the person
 * @param asker      the qualified name of the conversation that asked, or {@code null} for the person
 * @param link       the way back to an asker on another instance, or {@code null}
 * @param at         where the outcome is recorded: the turn that wrote the answer
 * @param askedAt    when the answer was given, in milliseconds since the epoch; a stated time counts from here
 */
record PromiseCheck(String prompt, String answerText, String requestId, String asker, OpenRequests.RemoteLink link,
                    TurnStep at, long askedAt) {

    /**
     * The place in the I/O log a decision is written to.
     *
     * @param session the I/O log session, or -1 when none is kept
     * @param turn    the turn's number in it
     * @param step    the step's number in the turn
     */
    record TurnStep(long session, int turn, int step) {}
}
