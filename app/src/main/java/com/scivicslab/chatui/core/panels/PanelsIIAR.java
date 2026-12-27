package com.scivicslab.chatui.core.panels;

import com.scivicslab.turingworkflow.workflow.IIActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

/**
 * The actor {@value Panels#ACTOR}: owns {@link Panels} and is the parent of every panel's actor.
 *
 * <p>It declares no workflow actions: reading a panel's jar again is for the person at the screen, not for a
 * workflow, which an LLM may have written.</p>
 */
public class PanelsIIAR extends IIActorRef<Panels> {

    public PanelsIIAR(Panels panels, IIActorSystem system) {
        super(Panels.ACTOR, panels, system);
    }
}
