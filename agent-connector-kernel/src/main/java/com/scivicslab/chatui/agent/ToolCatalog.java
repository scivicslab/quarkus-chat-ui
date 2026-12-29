package com.scivicslab.chatui.agent;

import com.scivicslab.chatui.plugin.ConversationTool;
import com.scivicslab.chatui.plugin.ToolParameter;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The one place a harness tool is defined: its name, what it does, its arguments with their JSON Schema
 * types, and whether it drives the conversation ({@code ToolCatalogAndChatUiMcpServer_261120_oo01}).
 *
 * <p>Two things are made from a definition. The {@code <invoke>} path (the claude and codex providers)
 * shows the model {@link Spec#invokeDescription()}; chat-ui's MCP server and the tool-calling path show
 * {@link Spec#inputSchema()} with {@link Spec#description()}. A tool that drives the conversation changes
 * the running turn's state (request ids, open requests, the turn-ending question), so it is run only by
 * the conversation's own agent loop and never offered through the MCP server.</p>
 *
 * <p>This class is part of agent-connector-kernel. It holds {@link Spec}, the helpers that render it, and the
 * definitions of the tools agent-connector-kernel runs itself ({@link #coreTools()}). The full list a
 * conversation is shown, including the tools that operate ConversationSquad actors, is the app's
 * {@code ConversationToolCatalog}, which places these core definitions where they always stood.</p>
 */
public final class ToolCatalog {

    /**
     * One tool's definition.
     *
     * @param name                the name the model calls it by
     * @param description         what it does, in words that do not depend on how the call is written
     * @param parameters          its arguments, in signature order
     * @param drivesConversation  whether it changes the running turn's state
     * @param readOnly            whether it has no side effect, so a response's calls to it and to other such tools
     *                            may run at the same time ({@link #READ_ONLY_TOOLS}); false unless a definition says so
     */
    public record Spec(String name, String description, List<ToolParameter> parameters, boolean drivesConversation,
                       boolean readOnly) {

        /** A definition that is not read-only. */
        public Spec(String name, String description, List<ToolParameter> parameters, boolean drivesConversation) {
            this(name, description, parameters, drivesConversation, false);
        }

        /** @return the argument names in signature order */
        public List<String> signature() {
            return parameters.stream().map(ToolParameter::name).toList();
        }

        /** @return the names of the arguments the tool cannot run without, in signature order */
        public List<String> required() {
            return parameters.stream().filter(ToolParameter::required).map(ToolParameter::name).toList();
        }

        /**
         * The entry the {@code <invoke>} path lists under "Available tools": {@code - name(args): }, the
         * description, and the sentence naming the required parameter tags, wrapped and ended by a newline.
         *
         * @return the entry text
         */
        public String invokeDescription() {
            String text = "- " + name + "(" + String.join(", ", signature()) + "): " + description
                    + requiredSentence(required());
            return wrap(text, 100) + "\n";
        }

        /** @return the arguments as a JSON Schema object ({@code type}, {@code properties}, {@code required}) */
        public JSONObject inputSchema() {
            JSONObject properties = new JSONObject();
            for (ToolParameter p : parameters) {
                JSONObject prop = new JSONObject().put("type", p.type());
                if (!p.description().isEmpty()) prop.put("description", p.description());
                properties.put(p.name(), prop);
            }
            return new JSONObject().put("type", "object").put("properties", properties)
                    .put("required", new JSONArray(required()));
        }
    }

    /**
     * The tools with no side effect: they only read (files, documents, the state of conversations, the web). When every
     * call of one response is to one of these, the calls may run at the same time; one call to any other tool makes the
     * whole response run in order. This is the one place the list is kept; {@link #define} and {@link #ofPlugin} set
     * {@link Spec#readOnly()} from it, and a tool is matched by its name.
     */
    public static final java.util.Set<String> READ_ONLY_TOOLS = java.util.Set.of(
            "read", "calc", "search_docs", "list_references", "load_skill", "list_running_tools", "list_chats",
            "list_providers", "list_chat_models", "get_chat_status", "get_chat_log", "get_request_messages",
            "fetch", "web_search", "scholar_search");

    private static final Map<String, Spec> CORE = core();

    private ToolCatalog() {
    }

    /** @return the tools agent-connector-kernel runs itself, keyed by name */
    public static Map<String, Spec> coreTools() {
        return CORE;
    }

    /** @return the core tool {@code name}, or {@code null} when there is none */
    public static Spec core(String name) {
        return CORE.get(name);
    }

    /**
     * Makes one definition. Line breaks and the spaces around them in {@code description} become one space, so
     * a definition can be written as a text block.
     *
     * @return the definition
     */
    public static Spec define(String name, String description, List<ToolParameter> parameters,
                              boolean drivesConversation) {
        return new Spec(name, description.strip().replaceAll("\\s*\\n\\s*", " "), parameters, drivesConversation,
                READ_ONLY_TOOLS.contains(name));
    }

    /**
     * @param tool a plugin tool
     * @return its definition: the description after its {@code - name(args): } head, and its parameters
     */
    public static Spec ofPlugin(ConversationTool tool) {
        String text = tool.description().strip();
        int colon = text.indexOf("):");
        String description = colon >= 0 ? text.substring(colon + 2).strip() : text;
        description = description.replaceAll("\\s*\\n\\s*", " ");
        return new Spec(tool.name(), description, tool.parameters(), false, READ_ONLY_TOOLS.contains(tool.name()));
    }

    /**
     * @param required the required arguments, in signature order
     * @return the sentence telling the model which parameter tags a call must carry, with a leading space;
     *         empty when none is required
     */
    static String requiredSentence(List<String> required) {
        if (required.isEmpty()) return "";
        List<String> quoted = required.stream().map(a -> "\"" + a + "\"").toList();
        if (quoted.size() == 1) return " Requires a " + quoted.get(0) + " <parameter> tag.";
        String list = String.join(", ", quoted.subList(0, quoted.size() - 1)) + " and " + quoted.get(quoted.size() - 1);
        return " Requires " + list + " <parameter> tags.";
    }

    /** Wraps {@code text} at word boundaries to at most {@code width} characters, indenting continuations by two. */
    static String wrap(String text, int width) {
        StringBuilder out = new StringBuilder();
        StringBuilder line = new StringBuilder();
        for (String word : text.split(" ")) {
            if (word.isEmpty()) continue;
            if (line.length() > 0 && line.length() + 1 + word.length() > width) {
                out.append(line).append('\n');
                line.setLength(0);
                line.append("  ");
            }
            if (line.length() > 0 && !line.toString().equals("  ")) line.append(' ');
            line.append(word);
        }
        return out.append(line).toString();
    }

    private static void add(Map<String, Spec> m, String name, String description, List<ToolParameter> parameters,
                            boolean drivesConversation) {
        m.put(name, define(name, description, parameters, drivesConversation));
    }

    private static Map<String, Spec> core() {
        Map<String, Spec> m = new LinkedHashMap<>();
        add(m, "read", """
                read a file, or a directory recursively, under the working directory. For several files put one
                path per line in "path" rather than reading their parent directory. A read of more than
                4,000,000 characters or 1,000 files stops early and lists the paths it did not reach.
                """,
                List.of(
                    new ToolParameter("path", "string", true, "")),
                false);
        add(m, "calc", """
                evaluate a Java arithmetic expression, e.g. 23*47 or Math.sqrt(16).
                """,
                List.of(
                    new ToolParameter("expression", "string", true, "")),
                false);
        add(m, "search_docs", """
                search this team's internal documentation (mostly Japanese; search in that language). It returns
                a ranked list of CANDIDATE documents (title, id, source path, short summary), not the answer: a
                summary says what a document is about, not what it says, so call read on the "path" of the
                relevant candidates, more than one when unsure, before answering. Word, term-frequency and
                meaning searches always run and are merged; a candidate found by more than one of them is the
                strongest. "node" optionally names another html-saurus node; the default is the default portal.
                """,
                List.of(
                    new ToolParameter("query", "string", true, ""),
                    new ToolParameter("node", "string", false, "")),
                false);
        add(m, "list_references", """
                follow the links to the next page an author declared between documents, starting from the "id" a
                search_docs candidate printed. "direction": "forward" (default) returns the pages to read next
                after it, "backward" those that name it as a next page (at most 30, said when it stops). What a
                document requires you to know first, and its literature, are written in the document: read it. "relation" keeps one kind
                of edge, any kind the author wrote; omit it for all. Not a search: it reaches a document whose
                wording never matches the question. It returns candidates like search_docs, so read a path to
                see what a document says. "node" as in search_docs.
                """,
                List.of(
                    new ToolParameter("id", "string", true, ""),
                    new ToolParameter("direction", "string", false, ""),
                    new ToolParameter("relation", "string", false, ""),
                    new ToolParameter("node", "string", false, "")),
                false);
        add(m, "write", """
                save text to a file under the working directory; missing parent directories are created. An
                existing file is OVERWRITTEN, not appended to. The reply gives the absolute path and the number
                of characters written.
                """,
                List.of(
                    new ToolParameter("path", "string", true, ""),
                    new ToolParameter("content", "string", false, "")),
                false);
        add(m, "edit", """
                replace the exact text old_string with new_string in an existing file under the working directory.
                old_string must match exactly, spaces and line breaks included, and occur once (add surrounding
                lines until unique) unless replace_all is "true". Nothing changes when it is absent or not
                unique, and the reply says which. Use write for a new file or a full rewrite.
                """,
                List.of(
                    new ToolParameter("path", "string", true, ""),
                    new ToolParameter("old_string", "string", true, ""),
                    new ToolParameter("new_string", "string", true, ""),
                    new ToolParameter("replace_all", "boolean", false, "")),
                false);
        add(m, "remove", """
                take one file away from the working directory: it is MOVED to .trash/<timestamp>/ keeping its
                path, not deleted, and the reply gives both paths. One file per call; a directory is refused.
                Emptying the trash is a person's job.
                """,
                List.of(
                    new ToolParameter("path", "string", true, "")),
                false);
        return Collections.unmodifiableMap(m);
    }
}
