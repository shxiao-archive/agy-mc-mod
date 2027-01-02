package com.agy.mc.command;

import com.agy.mc.AgyTerminalMod;
import com.agy.mc.agent.AutoNotifier;
import com.agy.mc.config.AgyConfig;
import com.agy.mc.mcp.MinecraftMcpServer;
import com.agy.mc.network.TerminalPayloads;
import com.agy.mc.session.AgySessionManager;
import com.agy.mc.session.AgyUpdater;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.Permissions;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class AgyCommand {
    private AgyCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("agy")
                .requires(AgyCommand::hasPermission)
                .executes(ctx -> openTerminal(ctx.getSource(), false))
                .then(Commands.literal("restart").executes(ctx -> openTerminal(ctx.getSource(), true)))
                .then(Commands.literal("stop").executes(ctx -> stopTerminal(ctx.getSource())))
                .then(Commands.literal("status").executes(ctx -> showStatus(ctx.getSource())))
                .then(Commands.literal("update").executes(ctx -> updateCli(ctx.getSource())))
                .then(Commands.literal("auto")
                        .executes(ctx -> showAuto(ctx.getSource()))
                        .then(Commands.literal("on").executes(ctx -> setAuto(ctx.getSource(), true)))
                        .then(Commands.literal("off").executes(ctx -> setAuto(ctx.getSource(), false))))
                .then(Commands.literal("project")
                        .executes(ctx -> listProjects(ctx.getSource()))
                        .then(Commands.argument("target", StringArgumentType.greedyString())
                                .suggests((ctx, builder) -> {
                                    List<String> suggestions = new ArrayList<>();
                                    suggestions.add("default");
                                    AgyConfig cfg = AgyTerminalMod.getConfig();
                                    if (cfg != null && cfg.projects != null) {
                                        suggestions.addAll(cfg.projects.keySet());
                                    }
                                    return SharedSuggestionProvider.suggest(suggestions, builder);
                                })
                                .executes(ctx -> switchProject(
                                        ctx.getSource(),
                                        StringArgumentType.getString(ctx, "target")
                                )))));
    }

    public static boolean hasPermission(CommandSourceStack source) {
        AgyConfig cfg = AgyTerminalMod.getConfig();
        if (cfg == null || !cfg.requireOp) {
            return true;
        }
        Permission required = switch (cfg.minPermissionLevel) {
            case 1 -> Permissions.COMMANDS_MODERATOR;
            case 3 -> Permissions.COMMANDS_ADMIN;
            case 4 -> Permissions.COMMANDS_OWNER;
            default -> Permissions.COMMANDS_GAMEMASTER;
        };
        return source.permissions().hasPermission(required);
    }

    private static int showAuto(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        AutoNotifier notifier = AgyTerminalMod.getNotifier();
        if (player == null || notifier == null) {
            source.sendFailure(Component.literal("This command must be run by a player in-game."));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("[Agy] 自动模式: " + (notifier.isEnabled(player.getUUID()) ? "开启" : "关闭")
                + "。开启后，受伤、低血量、附近敌对生物、任务结束等事件会自动发送到你的 agy 终端。用法: /agy auto on|off").withStyle(ChatFormatting.GRAY), false);
        return 1;
    }

    private static int setAuto(CommandSourceStack source, boolean on) {
        ServerPlayer player = source.getPlayer();
        AutoNotifier notifier = AgyTerminalMod.getNotifier();
        if (player == null || notifier == null) {
            source.sendFailure(Component.literal("This command must be run by a player in-game."));
            return 0;
        }
        notifier.setEnabled(player.getUUID(), on);
        source.sendSuccess(() -> Component.literal(on
                ? "[Agy] 自动模式已开启：游戏事件会发送到你的 agy 终端（需要先用 /agy 打开会话）。在聊天中输入 @agy <内容> 也可以给它发消息。"
                : "[Agy] 自动模式已关闭。").withStyle(ChatFormatting.GREEN), false);
        return 1;
    }

    private static int openTerminal(CommandSourceStack source, boolean restart) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.literal("This command must be run by a player in-game."));
            return 0;
        }
        if (!ServerPlayNetworking.canSend(player, TerminalPayloads.OpenTerminalPayload.TYPE)) {
            source.sendFailure(Component.literal(
                    "[Agy Terminal] 你的 Minecraft 客户端未安装 agy-terminal Mod，无法打开游戏内终端 GUI。请将同一个 mod jar 放入客户端 mods 文件夹！"));
            return 0;
        }

        AgySessionManager mgr = AgyTerminalMod.getSessionManager();
        if (mgr == null) {
            source.sendFailure(Component.literal("[Agy Terminal] Session manager is not initialized."));
            return 0;
        }
        if (restart) {
            mgr.stopSession(player.getUUID());
        }
        boolean running = mgr.hasActiveSession(player.getUUID());
        MinecraftMcpServer mcp = AgyTerminalMod.getMcpServer();
        String projectLabel = mgr.getCurrentProjectLabel(player);
        String status = projectLabel + " | MCP: " + (mcp != null && mcp.isRunning() ? "ON" : "OFF");

        ServerPlayNetworking.send(player, new TerminalPayloads.OpenTerminalPayload(running, status));
        return 1;
    }

    private static int listProjects(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        AgySessionManager mgr = AgyTerminalMod.getSessionManager();
        AgyConfig cfg = AgyTerminalMod.getConfig();
        if (player == null || mgr == null || cfg == null) {
            source.sendFailure(Component.literal("This command must be run by a player in-game."));
            return 0;
        }

        String label = mgr.getCurrentProjectLabel(player);
        String target = mgr.getCurrentProjectTarget(player);
        String currentDesc = target.isBlank()
                ? label + (cfg.isolatePlayerWorkspaces ? " (独立默认目录)" : " (共享默认目录)")
                : label + " -> " + target;

        source.sendSuccess(() -> Component.literal("=== Agy 项目工作区 ===").withStyle(ChatFormatting.AQUA), false);
        source.sendSuccess(() -> Component.literal("• 当前项目: " + currentDesc).withStyle(ChatFormatting.GREEN), false);
        source.sendSuccess(() -> clickableSwitch("default", "个人默认独立目录"), false);

        if (cfg.projects != null && !cfg.projects.isEmpty()) {
            for (Map.Entry<String, String> entry : cfg.projects.entrySet()) {
                source.sendSuccess(() -> clickableSwitch(entry.getKey(), entry.getValue()), false);
            }
        }
        source.sendSuccess(() -> Component.literal("用法: /agy project <预设名 | 个人子项目名 | 允许的路径>")
                .withStyle(ChatFormatting.GRAY), false);
        return 1;
    }

    private static Component clickableSwitch(String name, String desc) {
        String cmd = "/agy project " + name;
        return Component.literal("  ")
                .append(Component.literal("[" + name + "]").setStyle(
                        Style.EMPTY
                                .withColor(ChatFormatting.GOLD)
                                .withUnderlined(true)
                                .withClickEvent(new ClickEvent.RunCommand(cmd))
                                .withHoverEvent(new HoverEvent.ShowText(Component.literal("点击切换到 " + name + "\n" + desc)))
                ))
                .append(Component.literal(" " + desc).withStyle(ChatFormatting.GRAY));
    }

    private static int switchProject(CommandSourceStack source, String target) {
        ServerPlayer player = source.getPlayer();
        AgySessionManager mgr = AgyTerminalMod.getSessionManager();
        if (player == null || mgr == null) {
            source.sendFailure(Component.literal("This command must be run by a player in-game."));
            return 0;
        }

        AgySessionManager.ProjectSwitchResult result = mgr.selectProject(player, target);
        if (!result.ok()) {
            source.sendFailure(Component.literal("[Agy] 切换失败: " + result.error()));
            return 0;
        }

        String display = result.target().isBlank() ? result.label() + " (默认独立目录)" : result.label() + " (" + result.target() + ")";
        source.sendSuccess(() -> Component.literal("[Agy] 已切换项目到: " + display).withStyle(ChatFormatting.GREEN), false);

        // If client has the mod, reopen terminal immediately in the newly selected project
        if (ServerPlayNetworking.canSend(player, TerminalPayloads.OpenTerminalPayload.TYPE)) {
            MinecraftMcpServer mcp = AgyTerminalMod.getMcpServer();
            String status = result.label() + " | MCP: " + (mcp != null && mcp.isRunning() ? "ON" : "OFF");
            ServerPlayNetworking.send(player, new TerminalPayloads.OpenTerminalPayload(false, status));
        }
        return 1;
    }

    private static int stopTerminal(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.literal("This command must be run by a player."));
            return 0;
        }
        AgySessionManager mgr = AgyTerminalMod.getSessionManager();
        if (mgr != null) {
            mgr.stopSessionAndNotify(player);
        }
        source.sendSuccess(() -> Component.literal("[Agy Terminal] 已停止当前 agy 终端会话。").withStyle(ChatFormatting.YELLOW), false);
        return 1;
    }

    private static int updateCli(CommandSourceStack source) {
        AgyUpdater updater = AgyTerminalMod.getUpdater();
        AgyConfig cfg = AgyTerminalMod.getConfig();
        if (updater == null || cfg == null) {
            source.sendFailure(Component.literal("[Agy] Updater is not initialized."));
            return 0;
        }
        if (cfg.loadError != null) {
            source.sendFailure(Component.literal("[Agy] config/agy-terminal.json 损坏，无法更新: " + cfg.loadError));
            return 0;
        }
        if (updater.isUpdating()) {
            source.sendSuccess(() -> Component.literal("[Agy] agy CLI 更新正在进行中，请稍候。").withStyle(ChatFormatting.YELLOW), false);
            return 1;
        }

        source.sendSuccess(() -> Component.literal("[Agy] 正在检查并更新 agy CLI...").withStyle(ChatFormatting.GRAY), false);
        var server = source.getServer();
        ServerPlayer caller = source.getPlayer();
        java.util.UUID callerId = caller != null ? caller.getUUID() : null;

        Thread.ofVirtual().name("agy-cmd-update").start(() -> {
            AgyUpdater.UpdateResult res = updater.updateNow();
            server.execute(() -> {
                CommandSourceStack replyTarget = source;
                ServerPlayer onlinePlayer = callerId != null ? server.getPlayerList().getPlayer(callerId) : null;
                if (callerId != null) {
                    if (onlinePlayer == null) return;
                    replyTarget = onlinePlayer.createCommandSourceStack();
                }

                if (!res.ok()) {
                    replyTarget.sendFailure(Component.literal("[Agy] agy CLI 更新失败: " + res.message()));
                    return;
                }
                if (res.skipped()) {
                    replyTarget.sendSuccess(() -> Component.literal("[Agy] " + res.message()).withStyle(ChatFormatting.YELLOW), false);
                    return;
                }
                if (res.updated()) {
                    String ver = (!res.beforeVersion().isEmpty() && !res.afterVersion().isEmpty())
                            ? res.beforeVersion() + " -> " + res.afterVersion()
                            : res.message();
                    AgySessionManager mgr = AgyTerminalMod.getSessionManager();
                    boolean hasActive = onlinePlayer != null && mgr != null && mgr.hasActiveSession(onlinePlayer.getUUID());
                    String hint = hasActive ? "（当前终端正在运行，执行 /agy restart 后生效）" : "";
                    replyTarget.sendSuccess(() -> Component.literal("[Agy] agy CLI 已更新: " + ver + hint)
                            .withStyle(ChatFormatting.GREEN), false);
                } else {
                    String ver = !res.afterVersion().isEmpty() ? " (" + res.afterVersion() + ")" : "";
                    replyTarget.sendSuccess(() -> Component.literal("[Agy] agy CLI 已是最新版本" + ver + "。")
                            .withStyle(ChatFormatting.GREEN), false);
                }
            });
        });
        return 1;
    }

    private static int showStatus(CommandSourceStack source) {
        AgyConfig cfg = AgyTerminalMod.getConfig();
        MinecraftMcpServer mcp = AgyTerminalMod.getMcpServer();
        AgySessionManager mgr = AgyTerminalMod.getSessionManager();
        boolean mcpUp = mcp != null && mcp.isRunning();
        int active = mgr != null ? mgr.getActiveSessionCount() : 0;

        source.sendSuccess(() -> Component.literal("=== Agy Terminal " + AgyTerminalMod.version() + " & MCP Status ===").withStyle(ChatFormatting.AQUA), false);
        ServerPlayer player = source.getPlayer();
        if (player != null && mgr != null) {
            String proj = mgr.getCurrentProjectLabel(player);
            source.sendSuccess(() -> Component.literal("• 当前项目: " + proj
                    + (cfg.isolatePlayerWorkspaces ? " (玩家目录独立)" : "")).withStyle(ChatFormatting.GREEN), false);
        }
        source.sendSuccess(() -> Component.literal("• Backend Mode: " + cfg.agyMode
                + ("bridge".equalsIgnoreCase(cfg.agyMode)
                ? " (" + cfg.bridgeHost + ":" + cfg.bridgePort + ")"
                : " (" + cfg.agyCommand + ")")).withStyle(ChatFormatting.GRAY), false);
        source.sendSuccess(() -> Component.literal("• Active PTY Sessions: " + active).withStyle(ChatFormatting.GRAY), false);
        AgyUpdater updater = AgyTerminalMod.getUpdater();
        String autoUpdateDesc;
        if ("bridge".equalsIgnoreCase(cfg.agyMode)) {
            autoUpdateDesc = "由 bridge 管理（/agy update 可手动触发）";
        } else if (!cfg.autoUpdateAgy) {
            autoUpdateDesc = "OFF";
        } else if (cfg.autoUpdateIntervalHours > 0) {
            autoUpdateDesc = "ON (每 " + cfg.autoUpdateIntervalHours + " 小时)";
        } else {
            autoUpdateDesc = "ON (仅启动时)";
        }
        AgyUpdater.UpdateResult last = updater != null ? updater.getLastResult() : null;
        if (last != null && !last.afterVersion().isEmpty()) {
            autoUpdateDesc += " | CLI " + last.afterVersion();
        }
        final String finalAutoUpdateDesc = autoUpdateDesc;
        source.sendSuccess(() -> Component.literal("• Auto-Update: " + finalAutoUpdateDesc).withStyle(ChatFormatting.GRAY), false);
        source.sendSuccess(() -> Component.literal("• MCP: " + (mcpUp ? "运行中 @ " + mcp.getEndpointUrl() + " (" + AgyTerminalMod.getToolCount() + " tools)" : "未启动"))
                .withStyle(mcpUp ? ChatFormatting.GREEN : ChatFormatting.RED), false);
        if (mcpUp) {
            String addCmd = "agy mcp add --type http -H \"Authorization: Bearer " + cfg.mcpAuthToken + "\" minecraft " + mcp.getEndpointUrl();
            source.sendSuccess(() -> Component.literal("[点击复制 MCP 注册命令]").setStyle(
                    Style.EMPTY
                            .withColor(ChatFormatting.GOLD)
                            .withUnderlined(true)
                            .withClickEvent(new ClickEvent.CopyToClipboard(addCmd))
                            .withHoverEvent(new HoverEvent.ShowText(Component.literal("Click to copy:\n" + addCmd)))
            ), false);
        }
        return 1;
    }
}
