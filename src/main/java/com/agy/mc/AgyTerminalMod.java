package com.agy.mc;

import com.agy.mc.command.AgyCommand;
import com.agy.mc.config.AgyConfig;
import com.agy.mc.mcp.MinecraftMcpServer;
import com.agy.mc.mcp.MinecraftMcpTools;
import com.agy.mc.network.TerminalPayloads;
import com.agy.mc.session.AgySessionManager;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

public class AgyTerminalMod implements ModInitializer {
    public static final String MOD_ID = "agyterminal";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static volatile AgyConfig config;
    private static volatile MinecraftMcpServer mcpServer;
    private static volatile AgySessionManager sessionManager;

    @Override
    public void onInitialize() {
        Path configPath = getConfigPath();
        config = AgyConfig.load(configPath);
        TerminalPayloads.registerTypes();

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                AgyCommand.register(dispatcher)
        );

        ServerPlayNetworking.registerGlobalReceiver(TerminalPayloads.TerminalOpenRequestPayload.TYPE, (payload, context) -> {
            var player = context.player();
            if (!AgyCommand.hasPermission(player.createCommandSourceStack())) {
                return;
            }
            AgySessionManager mgr = sessionManager;
            if (mgr != null) {
                mgr.ensureSession(player, payload.cols(), payload.rows(), payload.restart());
            }
        });

        ServerPlayNetworking.registerGlobalReceiver(TerminalPayloads.TerminalInputPayload.TYPE, (payload, context) -> {
            var player = context.player();
            if (!AgyCommand.hasPermission(player.createCommandSourceStack())) {
                return;
            }
            AgySessionManager mgr = sessionManager;
            if (mgr != null) {
                mgr.sendInput(player, payload.data());
            }
        });

        ServerPlayNetworking.registerGlobalReceiver(TerminalPayloads.TerminalResizePayload.TYPE, (payload, context) -> {
            var player = context.player();
            if (!AgyCommand.hasPermission(player.createCommandSourceStack())) {
                return;
            }
            AgySessionManager mgr = sessionManager;
            if (mgr != null) {
                mgr.resize(player, payload.cols(), payload.rows());
            }
        });

        ServerPlayNetworking.registerGlobalReceiver(TerminalPayloads.TerminalControlPayload.TYPE, (payload, context) -> {
            var player = context.player();
            if (!AgyCommand.hasPermission(player.createCommandSourceStack())) {
                return;
            }
            AgySessionManager mgr = sessionManager;
            if (mgr == null) return;
            switch (payload.action()) {
                case "stop" -> mgr.stopSessionAndNotify(player);
                case "restart" -> mgr.ensureSession(player, config.defaultCols, config.defaultRows, true);
                default -> {}
            }
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            config = AgyConfig.load(getConfigPath());
            if (config.mcpEnabled && config.loadError == null) {
                try {
                    MinecraftMcpTools tools = new MinecraftMcpTools(server, config);
                    MinecraftMcpServer mcp = new MinecraftMcpServer(config, tools);
                    mcp.start();
                    mcpServer = mcp;
                } catch (Exception e) {
                    LOGGER.error("Failed to start embedded Minecraft MCP server on {}:{}", config.mcpHost, config.mcpPort, e);
                }
            }
            Path gameDir = FabricLoader.getInstance().getGameDir();
            Path configDir = FabricLoader.getInstance().getConfigDir();
            sessionManager = new AgySessionManager(server, gameDir, configDir, config, mcpServer);
            try {
                sessionManager.prepareLocalWorkspace();
            } catch (Exception e) {
                LOGGER.warn("Could not pre-create agy workspace directory", e);
            }
            LOGGER.info("Agy Terminal & MCP ready! Run /agy in-game to launch the terminal GUI.");
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            AgySessionManager mgr = sessionManager;
            if (mgr != null) {
                mgr.stopSession(handler.getPlayer().getUUID());
            }
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (sessionManager != null) {
                sessionManager.shutdownAll();
                sessionManager = null;
            }
            if (mcpServer != null) {
                mcpServer.stop();
                mcpServer = null;
            }
        });
    }

    public static Path getConfigPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("agy-terminal.json");
    }

    public static AgyConfig getConfig() {
        return config;
    }

    public static MinecraftMcpServer getMcpServer() {
        return mcpServer;
    }

    public static AgySessionManager getSessionManager() {
        return sessionManager;
    }
}
