package com.scivicslab.chatui.harness;

import com.scivicslab.chatui.agent.ToolSet;
import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.chatui.plugin.ChatUiPlugin;
import com.scivicslab.chatui.plugin.LlmProviderFactory;
import com.scivicslab.chatui.plugin.ProviderChoice;
import com.scivicslab.chatui.plugin.ProviderCreationContext;

import java.nio.file.Path;
import java.util.List;

/**
 * The plugin that adds Claude Code and Codex as provider kinds
 * ({@code ProviderAndToolPlugins_260912_oo01}). An instance started without this jar has no code
 * that starts either CLI; one started with it offers them in the provider dropdown.
 *
 * <p>The settings every harness provider shares are read from the body's configuration through
 * the creation context, under the keys {@code CliHarnessProvider_260912_oo01} defined:
 * {@code chat-ui.harness.permission-mode}, {@code chat-ui.harness.session-dir},
 * {@code chat-ui.harness.claude-model}, {@code chat-ui.harness.codex-model},
 * {@code chat-ui.harness.codex-sandbox} ({@code CodexOnAppServer_261229_oo01}), and
 * {@code chat-ui.harness.claude-projects-dir} ({@code GetChatLogReadsPersistedHistory_261119_oo01}).</p>
 */
public class HarnessPlugin implements ChatUiPlugin {

    @Override public String id() { return "harness"; }

    @Override
    public List<LlmProviderFactory> providerFactories() {
        return List.of(new ClaudeCodeFactory(), new CodexFactory());
    }

    /** The settings of every harness provider. The defaults are the body's: its list of options is the only one. */
    static HarnessSettings settings(ProviderCreationContext ctx) {
        return new HarnessSettings(
                required(ctx, "chat-ui.harness.permission-mode"),
                Path.of(required(ctx, "chat-ui.harness.session-dir")),
                ctx.httpPort(),
                required(ctx, "chat-ui.harness.claude-model"),
                ctx.configOr("chat-ui.harness.codex-model", null),
                Path.of(required(ctx, "chat-ui.harness.claude-projects-dir")),
                required(ctx, "chat-ui.harness.codex-sandbox"));
    }

    private static String required(ProviderCreationContext ctx, String option) {
        String value = ctx.configOr(option, null);
        if (value == null) throw new IllegalArgumentException(option + " is empty");
        return value;
    }

    /** {@code claude}: with its own tools (harness set), or with them switched off (full set). */
    static final class ClaudeCodeFactory implements LlmProviderFactory {
        @Override public String kind() { return ClaudeCodeProvider.ID; }
        @Override public void requireUsable() { HarnessCli.CLAUDE.requireInstalled(); }

        @Override
        public List<ProviderChoice> choices() {
            return List.of(
                new ProviderChoice(ClaudeCodeProvider.ID, ToolSet.HARNESS, "Claude Code"),
                new ProviderChoice(ClaudeCodeProvider.ID, ToolSet.FULL, "Claude Code (harness tools off)"));
        }

        @Override
        public LlmProvider create(ProviderCreationContext ctx) {
            return new ClaudeCodeProvider(settings(ctx), ctx.projectId(), ctx.chatId(), ctx.workingDir(), ctx.toolSet(),
                    ctx.mcp());
        }
    }

    /** {@code codex}: always with its own tools (harness set), since Codex cannot disable them. */
    static final class CodexFactory implements LlmProviderFactory {
        @Override public String kind() { return CodexProvider.ID; }
        @Override public void requireUsable() { HarnessCli.CODEX.requireInstalled(); }

        @Override
        public List<ProviderChoice> choices() {
            return List.of(new ProviderChoice(CodexProvider.ID, ToolSet.HARNESS, "Codex"));
        }

        @Override
        public LlmProvider create(ProviderCreationContext ctx) {
            if (ctx.toolSet() != ToolSet.HARNESS) {
                throw new IllegalArgumentException("codex cannot disable its own tools, so its tool set is always harness");
            }
            return new CodexProvider(settings(ctx), ctx.projectId(), ctx.chatId(), ctx.workingDir(), ctx.mcp());
        }
    }
}
