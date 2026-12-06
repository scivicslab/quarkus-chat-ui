package com.scivicslab.chatui.core.actor;

import java.util.Map;

import com.scivicslab.chatui.kernel.StateOwner;
import java.util.HashMap;

/**
 * Remembers what a workflow said it was doing when it created an actor
 * ({@code ActorPurposeFromWorkflowNote_260831_oo01}).
 *
 * <p>A workflow transition carries a {@code note} — the sentence its author wrote to say what that
 * step is for. When a transition creates an actor, that sentence is the closest thing there is to
 * a statement of why the actor exists, and it is written by the person whose intent one wants to
 * read. It is shown in the Actors pane as the actor's tooltip.</p>
 *
 * <p><strong>The note is a claim, not a fact.</strong> Nothing checks that the actor does what the
 * note says, and nothing updates the note when the workflow changes. That is the point: seeing the
 * stated intent next to the actual behaviour is what makes a wrong intent visible.</p>
 *
 * <p>Actors that Java creates carry no note and show none.</p>
 */
public final class ActorNotes {

    private ActorNotes() {}

    /** The notes by actor name; one owner, an actor, holds them, and each use is a message to it. */
    private static final StateOwner<Map<String, String>> NOTES = new StateOwner<>("actor-notes", new HashMap<>());

    /**
     * Attaches a note to an actor just created by the transition that carries it. Does nothing without a note.
     *
     * @param actorName the new actor's registry name
     * @param note      the creating transition's note, or {@code null}
     */
    public static void record(String actorName, String note) {
        if (note == null || note.isBlank() || actorName == null) return;
        String stripped = note.strip();
        NOTES.run(m -> m.put(actorName, stripped));
    }

    /**
     * @param actorName an actor's registry name
     * @return what the workflow that created it said it was doing, or {@code null}
     */
    public static String noteOf(String actorName) {
        return NOTES.ask(m -> m.get(actorName));
    }
}
