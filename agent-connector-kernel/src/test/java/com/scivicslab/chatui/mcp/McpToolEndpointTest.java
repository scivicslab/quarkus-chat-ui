package com.scivicslab.chatui.mcp;

import com.scivicslab.chatui.agent.FileAccessScope;
import com.scivicslab.chatui.agent.ToolCatalog;
import com.scivicslab.chatui.agent.ToolSet;
import com.scivicslab.chatui.tool.DocsLookup;
import com.scivicslab.chatui.tool.ToolCallRecorder;
import com.scivicslab.chatui.tool.ToolExtension;
import com.scivicslab.chatui.tool.ToolRunner;
import com.scivicslab.chatui.tool.ToolScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A scope sees only its own tools, through the library MCP server's {@code ToolFilter} as through any other caller
 * (tasks/todo.md, Decision 12). Brought over from the deleted {@code McpRequestHandlerTest}.
 */
class McpToolEndpointTest {

    @Test
    void aScopeIsOfferedOnlyItsOwnToolsAndAnUnknownScopeNone(@TempDir Path root) {
        ToolRunner full = runner("s1", root, ToolSet.FULL);
        ToolRunner harness = runner("s2", root, ToolSet.HARNESS);
        McpToolEndpoint endpoint = new McpToolEndpoint(name -> switch (name) {
            case "s1" -> full;
            case "s2" -> harness;
            default -> null;
        });
        assertTrue(endpoint.offers("s1", "calc"));
        assertFalse(endpoint.offers("s2", "calc"), "HARNESS leaves out read, write, remove and calc");
        assertTrue(endpoint.offers("s2", "search_docs"));
        assertFalse(endpoint.offers("s3", "search_docs"), "an unknown scope");
        assertFalse(endpoint.offers(null, "search_docs"), "no scope");
        List<String> s1 = endpoint.list("s1").stream().map(ToolCatalog.Spec::name).toList();
        List<String> s2 = endpoint.list("s2").stream().map(ToolCatalog.Spec::name).toList();
        assertTrue(s1.containsAll(List.of("read", "write", "remove", "calc", "search_docs")), s1.toString());
        assertTrue(s2.contains("search_docs"), s2.toString());
        assertFalse(s2.contains("calc") || s2.contains("read"), s2.toString());
        assertTrue(endpoint.list("s3").isEmpty());
        assertEquals(new McpToolEndpoint.Result("1081", false), called(endpoint, "s1", "calc", "{\"expression\":\"23*47\"}"));
        assertTrue(called(endpoint, "s2", "calc", "{\"expression\":\"23*47\"}").isError(), "a tool outside the scope's share");
        assertTrue(called(endpoint, "s3", "calc", "{\"expression\":\"23*47\"}").isError(), "an unknown scope");
    }

    /** A scope with a hand-off has its calls run by the hand-off, never by its runner, and is offered what it offers. */
    @Test
    void aHandedOffScopeIsCalledThroughItsHandOff(@TempDir Path root) {
        ToolRunner full = runner("s1", root, ToolSet.FULL);
        List<String> handed = new java.util.ArrayList<>();
        McpCallHandOff handOff = new McpCallHandOff() {
            @Override public boolean offers(String tool) { return "ask_person".equals(tool) || "calc".equals(tool); }
            @Override public void call(String tool, String argumentsJson, java.util.function.Consumer<String> answered) {
                handed.add(tool + " " + argumentsJson);
                answered.accept("run by the conversation");
            }
        };
        McpToolEndpoint endpoint = new McpToolEndpoint(name -> "s1".equals(name) ? full : null,
                name -> "s1".equals(name) ? handOff : null);
        assertTrue(endpoint.offers("s1", "ask_person"), "a tool the runner does not offer, offered by the hand-off");
        assertFalse(endpoint.offers("s1", "read"), "the hand-off decides, not the runner");
        assertEquals(new McpToolEndpoint.Result("run by the conversation", false),
                called(endpoint, "s1", "calc", "{\"expression\":\"23*47\"}"));
        assertTrue(called(endpoint, "s1", "read", "{}").isError(), "a tool the hand-off does not offer is refused");
        assertEquals(List.of("calc {\"expression\":\"23*47\"}"), handed, "only the offered call was handed over");
    }

    /** What {@code tools/list} answers is the registered tools the scope is offered, in registration order. */
    @Test
    void offeredFromIsTheRegisteredToolsTheScopeIsOffered(@TempDir Path root) {
        ToolRunner full = runner("s1", root, ToolSet.FULL);
        ToolRunner harness = runner("s2", root, ToolSet.HARNESS);
        McpToolEndpoint endpoint = new McpToolEndpoint(name -> switch (name) { case "s1" -> full; case "s2" -> harness; default -> null; });
        List<ToolCatalog.Spec> registered = new java.util.ArrayList<>(ToolCatalog.coreTools().values());

        List<String> s1 = endpoint.offeredFrom(registered, "s1").stream().map(ToolCatalog.Spec::name).toList();
        List<String> s2 = endpoint.offeredFrom(registered, "s2").stream().map(ToolCatalog.Spec::name).toList();

        assertEquals(registered.stream().map(ToolCatalog.Spec::name).toList(), s1);
        assertEquals(s1.stream().filter(n -> ToolSet.HARNESS.contains(n)).toList(), s2, "the tool set's exclusions are left out");
        assertTrue(s1.size() > s2.size());
        assertTrue(endpoint.offeredFrom(registered, "s3").isEmpty(), "an unknown scope is offered nothing");
    }

    /** A scope with a hand-off is listed what the hand-off offers, as its requests would be. */
    @Test
    void offeredFromFollowsTheHandOff(@TempDir Path root) {
        ToolRunner full = runner("s1", root, ToolSet.FULL);
        McpCallHandOff handOff = new McpCallHandOff() {
            @Override public boolean offers(String tool) { return "ask_person".equals(tool) || "calc".equals(tool); }
            @Override public void call(String tool, String argumentsJson, java.util.function.Consumer<String> answered) { answered.accept(""); }
        };
        McpToolEndpoint endpoint = new McpToolEndpoint(name -> "s1".equals(name) ? full : null,
                name -> "s1".equals(name) ? handOff : null);
        List<ToolCatalog.Spec> registered = new java.util.ArrayList<>(ToolCatalog.coreTools().values());
        assertEquals(List.of("calc"), endpoint.offeredFrom(registered, "s1").stream().map(ToolCatalog.Spec::name).toList(),
                "only registered tools are listed, and only those the hand-off offers");
    }

    /** The answer of a call; every call here answers before {@code call} returns. */
    private static McpToolEndpoint.Result called(McpToolEndpoint endpoint, String scope, String tool, String args) {
        List<McpToolEndpoint.Result> answers = new java.util.ArrayList<>();
        endpoint.call(scope, tool, args, answers::add);
        assertEquals(1, answers.size(), "answered exactly once");
        return answers.get(0);
    }

    private static ToolRunner runner(String name, Path root, ToolSet set) {
        return new ToolRunner(new ToolScope(name, new FileAccessScope(root, List.of()), set, Map.of()),
                expression -> "1081", DocsLookup.HTTP, ToolExtension.NONE, ToolCallRecorder.NONE);
    }
}
