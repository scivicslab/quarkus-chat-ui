package com.scivicslab.chatui.mcp;

import com.scivicslab.chatui.agent.ToolCatalog;
import io.quarkiverse.mcp.server.ToolManager;
import io.quarkiverse.mcp.server.ToolResponse;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import com.scivicslab.chatui.kernel.BlockingJob;
import io.smallrye.mutiny.Uni;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.json.JSONObject;

import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * agent-connector-kernel's MCP server, on Quarkiverse quarkus-mcp-server (tasks/todo.md, Decision 12). The one MCP
 * server of an application: chat-ui's {@code /mcp}, and later ssh-connector's.
 *
 * <p>At start-up it registers every tool {@link McpScopes#tools()} names, with {@code ToolManager}
 * (https://docs.quarkiverse.io/quarkus-mcp-server/2.0.x/guides-implementing-tools.html, "Programmatic API"). A request
 * names its scope in the scope header ({@code agent-connector-kernel.mcp.scope-header}, by default
 * {@value McpAccess#DEFAULT_SCOPE_HEADER}); {@link McpScopeToolFilter} lists only that scope's tools, and a call runs
 * with that scope's runner on the thread that took the request. The key is checked before, by
 * {@link McpKeyMechanism}.</p>
 */
@ApplicationScoped
public class KernelMcpServer {

    private static final Logger LOG = Logger.getLogger(KernelMcpServer.class.getName());

    @Inject
    ToolManager toolManager;

    @Inject
    McpScopes scopes;

    @Inject
    CurrentVertxRequest currentRequest;

    @ConfigProperty(name = "agent-connector-kernel.mcp.scope-header", defaultValue = McpAccess.DEFAULT_SCOPE_HEADER)
    String scopeHeader;

    void register(@Observes StartupEvent event) {
        List<ToolCatalog.Spec> specs = scopes.tools();
        for (ToolCatalog.Spec spec : specs) {
            toolManager.newTool(spec.name())
                    .setDescription(spec.description())
                    .setInputSchema(new JsonObject(spec.inputSchema().toString()))
                    .setAsyncHandler(arguments -> call(spec.name(), arguments.args()))
                    .register();
        }
        LOG.info("MCP server offers " + specs.size() + " tools");
    }

    /**
     * Runs one {@code tools/call}; an observation that starts with {@code error: } is returned as an error result. A
     * handed-off call is answered by its conversation through the emitter, so no thread waits for it; any other call is
     * a blocking {@link BlockingJob} of its own, so it never blocks the event loop.
     */
    private Uni<ToolResponse> call(String tool, Map<String, Object> arguments) {
        String scope = scopeOfCurrentRequest();
        if (scope == null) {
            return Uni.createFrom().item(
                    ToolResponse.error("error: the request names no scope; send the " + scopeHeader + " header"));
        }
        McpToolEndpoint endpoint = new McpToolEndpoint(scopes::runnerOf, scopes::handOffOf);
        String argsJson = new JSONObject(arguments == null ? Map.of() : arguments).toString();
        return Uni.createFrom().emitter(emitter -> {
            if (endpoint.handsOff(scope)) {
                endpoint.call(scope, tool, argsJson, result -> emitter.complete(responseOf(result)));
                return;
            }
            BlockingJob.start("mcp-call-" + tool, () -> {
                endpoint.call(scope, tool, argsJson, result -> emitter.complete(responseOf(result)));
                return null;
            }, null).result().whenComplete((ignored, failure) -> {
                if (failure != null) emitter.complete(ToolResponse.error("error: " + failure.getMessage()));
            });
        });
    }

    private static ToolResponse responseOf(McpToolEndpoint.Result result) {
        return result.isError() ? ToolResponse.error(result.text()) : ToolResponse.success(result.text());
    }

    /** @return the scope the request being handled names in the scope header, or {@code null} when it names none */
    public String scopeOfCurrentRequest() {
        RoutingContext context = currentRequest.getCurrent();
        String value = context == null ? null : context.request().getHeader(scopeHeader);
        return value == null || value.isBlank() ? null : value.strip();
    }
}
