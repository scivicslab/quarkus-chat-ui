package com.scivicslab.chatui.suggestprompt;

/**
 * A conversation's place in the organization, as two facts. They are read from the live {@code Organization} every time
 * they are used and are never stored: a frame made while the organization was still empty must not keep saying that the
 * conversation has neither a superior nor subordinates. A conversation may have both.
 *
 * @param hasSuperior     whether the conversation has a superior
 * @param hasSubordinates whether it has at least one subordinate
 */
public record SuggestRelation(boolean hasSuperior, boolean hasSubordinates) {

    /** Neither a superior nor subordinates; also what is assumed when the organization does not answer. */
    public static final SuggestRelation NONE = new SuggestRelation(false, false);
}
