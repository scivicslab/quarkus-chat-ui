package com.scivicslab.chatui.core.options;

import com.scivicslab.chatui.agent.DocSearchTool;
import com.scivicslab.chatui.core.actor.ChatUiActorSystem;
import com.scivicslab.chatui.core.actor.Timekeeper;
import com.scivicslab.chatui.openaicompat.OpenAiCompatProvider;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Every option quarkus-chat-ui can be started with, and its default value ({@code StartupOptions_261228_oo01}). This is
 * the one list: {@link StartupOptionSources} supplies the defaults from it, {@link ChatUiMain} refuses a name that is not
 * in it, and {@link StartupOptionsLog} reports the options that differ from it. {@code README.md} explains each one.
 */
public final class StartupOptions {

    /** The option that names the YAML file. It is read before the others, so it is not an entry of the list. */
    public static final String CONFIG_FILE = "chat-ui.config";

    /** The prefix of the names this program owns; a name with it that is not in the list is a mistake. */
    static final String PREFIX = "chat-ui.";

    public static final String HTTP_PORT = "quarkus.http.port";

    /**
     * One option.
     *
     * @param name         its name, as written after {@code -D}
     * @param defaultValue the value when it is written nowhere, or {@code null} when it is then unset
     * @param secret       whether its value is kept out of the log
     */
    public record Option(String name, String defaultValue, boolean secret) {}

    private static final Map<String, Option> ALL = new LinkedHashMap<>();

    static {
        // What depends on the environment
        add(HTTP_PORT, "28030");
        add("chat-ui.servers", "http://localhost:8000");
        add("chat-ui.default-model", "default");    // the first model the server lists
        add("chat-ui.plugins", null);
        add("chat-ui.panels", null);
        add("chat-ui.comfyui.url", null);           // read by plugin-comfyui
        // Preferences and places of files
        add("chat-ui.keybind", "emacs");
        add("chat-ui.write-root", null);            // the directory the process was started in
        add("chat-ui.read-roots", null);
        add("chat-ui.skill-roots", "${user.home}/.claude/skills");
        add("chat-ui.images.dir", null);            // chat-ui-images in the directory the process was started in
        add("chat-ui.iolog.db-path", "chat-ui-iolog");
        add("chat-ui.docsearch.url", DocSearchTool.DEFAULT_BASE_URL);
        add("chat-ui.openalex.mailto", null);
        add("chat-ui.workflow-plugins", null);
        add("chat-ui.external-proxy.upstream-base-url", null);
        // Claude Code and Codex, read by plugin-harness
        add("chat-ui.harness.claude-model", "sonnet");
        add("chat-ui.harness.codex-model", null);   // the model Codex chooses
        add("chat-ui.harness.codex-sandbox", "danger-full-access"); // none, as with Claude Code
        add("chat-ui.harness.permission-mode", "bypassPermissions");
        add("chat-ui.harness.session-dir", "${user.home}/.chat-ui-with-audit-trail/harness-sessions");
        add("chat-ui.harness.claude-projects-dir", "${user.home}/.claude/projects");
        // Limits of time and amount
        add("chat-ui.max-reply-tokens", "" + OpenAiCompatProvider.DEFAULT_MAX_REPLY_TOKENS);
        add("chat-ui.max-observation-chars", "20000");
        add("chat-ui.window-limits", null);         // added to WindowLimits.DEFAULTS
        add("chat-ui.timekeeper.urgent-wait-minutes", "" + Timekeeper.DEFAULT_URGENT_WAIT_MINUTES);
        add("chat-ui.timekeeper.child-reply-warn-minutes", "" + Timekeeper.DEFAULT_CHILD_REPLY_WARN_MINUTES);
        add("chat-ui.suggest-prompt.update-interval-minutes", "" + ChatUiActorSystem.DEFAULT_SUGGEST_UPDATE_MINUTES);
        add("chat-ui.iolog.compress", "true");
        add("chat-ui.reminder-decision", "true");
        // Other instances
        add("chat-ui.workspace-url", null);
        add("chat-ui.peers", null);
        add("chat-ui.node-name", null);             // chat-ui-<port>
        add("chat-ui.actor-port", null);            // the port plus 1000
        // Tests only
        ALL.put("chat-ui.mcp.key-secret", new Option("chat-ui.mcp.key-secret", null, true));
    }

    private StartupOptions() {}

    private static void add(String name, String defaultValue) {
        ALL.put(name, new Option(name, defaultValue, false));
    }

    /** @return every option, in the order of the list */
    public static List<Option> all() {
        return List.copyOf(ALL.values());
    }

    /**
     * @param name an option of the list
     * @return its default value, or {@code null} when it is unset by default
     * @throws IllegalArgumentException when the list has no such option
     */
    public static String defaultOf(String name) {
        Option option = ALL.get(name);
        if (option == null) throw new IllegalArgumentException("not a start-up option: " + name);
        return option.defaultValue();
    }

    /**
     * @param written the names written on the command line or in the YAML file
     * @return those that start with {@code chat-ui.} and are not in the list, sorted; an item of a list
     *         ({@code chat-ui.servers[0]}) counts as the option itself
     */
    static List<String> unknownNames(Collection<String> written) {
        TreeSet<String> unknown = new TreeSet<>();
        for (String name : written) {
            String option = name.replaceFirst("\\[\\d+]$", "");
            if (option.startsWith(PREFIX) && !ALL.containsKey(option)) unknown.add(option);
        }
        return new ArrayList<>(unknown);
    }
}
