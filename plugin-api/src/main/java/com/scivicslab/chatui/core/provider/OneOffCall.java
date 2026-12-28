package com.scivicslab.chatui.core.provider;

import java.util.function.Supplier;

/**
 * A {@link OneOffRequest} that is ready to run. Choosing the model is quick and is done on the provider's actor;
 * {@code run} waits for the model, on whichever thread the caller can let wait.
 *
 * @param model the model that is asked
 * @param run   asks it; gives the reply, or {@code null} when the call failed
 */
public record OneOffCall(String model, Supplier<String> run) {}
