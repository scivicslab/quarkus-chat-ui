package com.scivicslab.chatui.mcp;

import java.util.function.Consumer;

/**
 * A scope whose MCP calls are run by someone else (tasks/todo.md, "Shrinking the composed prompt"). The call is
 * handed over and the request waits for the observation. chat-ui uses it for a conversation on a harness CLI: the
 * CLI's call becomes a step of the conversation's own agent loop, which runs it and answers.
 */
public interface McpCallHandOff {

    /** @return whether this scope is offered {@code tool} */
    boolean offers(String tool);

    /**
     * Hands one call over. The request does not wait here: the observation comes back through {@code answered}, called
     * once, on whatever thread the conversation answers on, possibly long after this method returned.
     *
     * @param tool          the tool's name
     * @param argumentsJson the call's arguments as a JSON object text
     * @param answered      receives the observation, or a text starting with {@code error: }
     */
    void call(String tool, String argumentsJson, Consumer<String> answered);
}
