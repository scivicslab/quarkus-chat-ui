package com.scivicslab.chatui.plugin;

/**
 * A provider that cannot be used on this machine now, for example because the command it runs is not installed
 * ({@code MissingCliError_261229_oo01}). The screen shows {@link #title} and {@link #detail} in a dialog; every other
 * caller is told {@link #getMessage}, which holds both.
 */
public class ProviderUnavailableException extends IllegalArgumentException {

    private final String title;
    private final String detail;

    /**
     * @param title  what is wrong, without a full stop
     * @param detail what was looked for, where, and what to do, in whole sentences
     */
    public ProviderUnavailableException(String title, String detail) {
        super(title + ". " + detail);
        this.title = title;
        this.detail = detail;
    }

    public String title() { return title; }

    public String detail() { return detail; }
}
