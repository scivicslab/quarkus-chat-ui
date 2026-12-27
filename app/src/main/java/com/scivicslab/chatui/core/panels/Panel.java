package com.scivicslab.chatui.core.panels;

/**
 * One screen of the right pane that is read from a jar of its own ({@code ReloadablePanels_261227_oo01}).
 *
 * @param name        its name in {@code chat-ui.panels}, e.g. {@code log-search}
 * @param title       what the right pane's menu calls it; the name while no version of the jar could be read
 * @param description one sentence for the line under the menu
 * @param jar         the path the jar is read from
 * @param jarTime     when the jar in use was written, or {@code ""} when none is in use
 * @param error       why the last read of the jar failed, or {@code ""} when it succeeded
 */
public record Panel(String name, String title, String description, String jar, String jarTime, String error) {

    /** @return this panel with the reason its jar could not be read; the version in use stays as it is */
    Panel failed(String why) {
        return new Panel(name, title, description, jar, jarTime, why);
    }
}
