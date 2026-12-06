package com.scivicslab.chatui.mcp;

import com.scivicslab.chatui.agent.ToolCatalog;
import com.scivicslab.chatui.tool.ToolRunner;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The MCP tools of a scope, with no transport in sight: which tools a scope is offered and what a call returns
 * ({@code ToolCatalogAndChatUiMcpServer_261120_oo01}, tasks/todo.md stage 6). {@link KernelMcpServer} and
 * {@link McpScopeToolFilter} call it, and pass no HTTP detail in.
 */
public final class McpToolEndpoint {

    /**
     * What a {@code tools/call} returned.
     *
     * @param text    the observation
     * @param isError whether it is an error, i.e. starts with {@code error: }
     */
    public record Result(String text, boolean isError) {
    }

    private final Function<String, ToolRunner> scopes;
    private final Function<String, McpCallHandOff> handOffs;

    /** @param scopes finds the runner of a scope name, or returns {@code null} when there is no such scope */
    public McpToolEndpoint(Function<String, ToolRunner> scopes) {
        this(scopes, name -> null);
    }

    /**
     * @param scopes   finds the runner of a scope name, or returns {@code null} when there is no such scope
     * @param handOffs finds who runs a scope's calls instead of its runner, or returns {@code null} when its runner
     *                 runs them
     */
    public McpToolEndpoint(Function<String, ToolRunner> scopes, Function<String, McpCallHandOff> handOffs) {
        this.scopes = scopes;
        this.handOffs = handOffs;
    }

    /** @return whether scope {@code scopeName} exists and is offered {@code tool} */
    public boolean offers(String scopeName, String tool) {
        McpCallHandOff handOff = scopeName == null ? null : handOffs.apply(scopeName);
        if (handOff != null) return handOff.offers(tool);
        ToolRunner runner = scopeName == null ? null : scopes.apply(scopeName);
        return runner != null && runner.offers(tool);
    }

    /** @return whether the calls of scope {@code scopeName} are handed over, so {@link #call} returns before the answer */
    public boolean handsOff(String scopeName) {
        return scopeName != null && handOffs.apply(scopeName) != null;
    }

    /**
     * Runs one call. A scope with a hand-off answers when its conversation does, so the continuation may run long after
     * this returned; any other scope runs the call here, and the continuation has run when this returns (that call
     * blocks, so the caller keeps it off an event loop).
     *
     * @param scopeName the scope the request names
     * @param tool      the tool's name
     * @param argsJson  the call's arguments as a JSON object text
     * @param answered  receives the observation, once; a scope that does not exist is an error
     */
    public void call(String scopeName, String tool, String argsJson, Consumer<Result> answered) {
        McpCallHandOff handOff = scopeName == null ? null : handOffs.apply(scopeName);
        if (handOff != null) {
            if (!handOff.offers(tool)) {
                answered.accept(resultOf("error: tool '" + tool + "' is not available in this conversation"));
                return;
            }
            handOff.call(tool, argsJson, observation -> answered.accept(resultOf(observation)));
            return;
        }
        ToolRunner runner = scopeName == null ? null : scopes.apply(scopeName);
        if (runner == null) {
            answered.accept(new Result("error: no such conversation: " + scopeName, true));
            return;
        }
        answered.accept(resultOf(runner.callFromMcp(tool, argsJson)));
    }

    private static Result resultOf(String observation) {
        return new Result(observation, observation.startsWith("error: "));
    }

    /**
     * The tools a {@code tools/list} request for scope {@code scopeName} answers, given the tools the server registers:
     * those {@link #offers} says the scope is offered, in the order they are registered. The server registers
     * {@link McpScopes#tools()} and {@link McpScopeToolFilter} applies {@code offers}, so this is the same list without
     * a request ({@link KernelMcpServer}).
     *
     * @param registered every tool the server registers, e.g. {@link McpScopes#tools()}
     * @return the definitions the scope is shown; empty when there is no such scope
     */
    public List<ToolCatalog.Spec> offeredFrom(List<ToolCatalog.Spec> registered, String scopeName) {
        List<ToolCatalog.Spec> specs = new ArrayList<>();
        for (ToolCatalog.Spec spec : registered) if (offers(scopeName, spec.name())) specs.add(spec);
        return specs;
    }

    /**
     * @return the definitions scope {@code scopeName} is offered: the core tools and the plugin tools it may call;
     *         empty when there is no such scope
     */
    public List<ToolCatalog.Spec> list(String scopeName) {
        ToolRunner runner = scopeName == null ? null : scopes.apply(scopeName);
        List<ToolCatalog.Spec> specs = new ArrayList<>();
        if (runner == null) return specs;
        ToolCatalog.coreTools().values().stream().filter(s -> runner.offers(s.name())).forEach(specs::add);
        runner.scope().pluginTools().values().stream().filter(t -> runner.offers(t.name()))
                .map(ToolCatalog::ofPlugin).forEach(specs::add);
        return specs;
    }
}
