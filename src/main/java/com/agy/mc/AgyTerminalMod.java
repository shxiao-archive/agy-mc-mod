package com.agy.mc;

import com.agy.mc.agent.AutoNotifier;
import com.agy.mc.agent.ClientLink;
import com.agy.mc.agent.EventFeed;
import com.agy.mc.agent.GameEvents;
import com.agy.mc.agent.RunningCalls;
import com.agy.mc.agent.WorldMemory;
import com.agy.mc.command.AgyCommand;
import com.agy.mc.config.AgyConfig;
import com.agy.mc.mcp.MinecraftMcpServer;
import com.agy.mc.mcp.MinecraftMcpTools;
import com.agy.mc.mcp.tools.ToolEnv;
import com.agy.mc.network.TerminalPayloads;
import com.agy.mc.protocol.AgentPayloads;
import com.agy.mc.session.AgySessionManager;
import com.agy.mc.session.AgyUpdater;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Timer;
import java.util.UUID;

public class AgyTerminalMod implements ModInitializer {
    public static final String MOD_ID = "agyterminal";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static volatile AgyConfig config;
    private static volatile MinecraftMcpServer mcpServer;
    private static volatile AgySessionManager sessionManager;
    private static volatile AgyUpdater updater;
    private static volatile MinecraftMcpTools tools;
    private static volatile EventFeed events;
    private static volatile ClientLink clientLink;
    private static volatile AutoNotifier notifier;
    private static final RunningCalls CALLS = new RunningCalls();

    @Override
    public void onInitialize() {
        Path configPath = getConfigPath();
        config = AgyConfig.load(configPath);
        TerminalPayloads.registerTypes();
        AgentPayloads.registerTypes();
        GameEvents.register();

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

        ServerPlayNetworking.registerGlobalReceiver(AgentPayloads.AgentResponse.TYPE, (payload, context) -> {
            if (payload.id() == 0 && payload.json().equals(AgentPayloads.STOP_KEY)) GameEvents.onStopKey(context.player());
            ClientLink link = clientLink;
            if (link != null) link.onResponse(context.player().getUUID(), payload.id(), payload.json());
        });

        ServerPlayNetworking.registerGlobalReceiver(AgentPayloads.AgentImagePart.TYPE, (payload, context) -> {
            ClientLink link = clientLink;
            if (link != null) link.onImagePart(context.player().getUUID(), payload.id(), payload.data());
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            AutoNotifier auto = notifier;
            if (auto != null && server.getTickCount() % 20 == 0) auto.tick(System.currentTimeMillis());
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            config = AgyConfig.load(getConfigPath());
            events = new EventFeed();
            clientLink = new ClientLink();
            notifier = new AutoNotifier(events, new AutoNotifier.Terminal() {
                @Override
                public boolean isRunning(UUID player) {
                    AgySessionManager mgr = sessionManager;
                    return mgr != null && mgr.hasActiveSession(player);
                }

                @Override
                public long typingUntil(UUID player) {
                    AgySessionManager mgr = sessionManager;
                    return mgr == null ? 0 : mgr.typingUntil(player);
                }

                @Override
                public void submit(UUID player, String line) {
                    AgySessionManager mgr = sessionManager;
                    if (mgr != null) mgr.submitLine(player, line);
                }
            });
            tools = new MinecraftMcpTools(new ToolEnv(server, config, clientLink, events, notifier, CALLS,
                    new WorldMemory(server.getWorldPath(LevelResource.ROOT).resolve("agy-terminal"))));
            if (config.mcpEnabled && config.loadError == null) {
                try {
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
            updater = new AgyUpdater(config, () -> {
                AgySessionManager mgr = sessionManager;
                return mgr == null ? 0 : mgr.getActiveSessionCount();
            });
            sessionManager.setOnSessionsIdle(updater::onSessionsIdle);
            if (config.loadError == null) {
                updater.start();
            }
            try {
                sessionManager.prepareLocalWorkspace();
            } catch (Exception e) {
                LOGGER.warn("Could not pre-create agy workspace directory", e);
            }
            LOGGER.info("Agy Terminal & MCP ready! Run /agy in-game to launch the terminal GUI.");
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID player = handler.getPlayer().getUUID();
            AgySessionManager mgr = sessionManager;
            if (mgr != null) {
                mgr.stopSession(player);
            }
            if (events != null) {
                notifier.setEnabled(player, false);
                clientLink.onDisconnect(player);
                events.forget(player);
                GameEvents.forget(player);
            }
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (updater != null) {
                updater.stop();
                updater = null;
            }
            if (sessionManager != null) {
                sessionManager.shutdownAll();
                sessionManager = null;
            }
            if (mcpServer != null) {
                mcpServer.stop();
                mcpServer = null;
            }
            notifier = null;
            events = null;
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            if (server.isDedicatedServer() && FabricLoader.getInstance().isModLoaded("worldedit")) endWorldEditTimer();
        });
    }

    /**
     * WorldEdit 7.4.5 starts this timer with the first schematic command and never ends it. It is no daemon, so Java would go on
     * after the world is saved, until something kills it.
     */
    private static void endWorldEditTimer() {
        try {
            Field timer = Class.forName("com.sk89q.worldedit.command.util.FutureProgressListener").getDeclaredField("timer");
            timer.setAccessible(true);
            ((Timer) timer.get(null)).cancel();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            LOGGER.warn("Could not end WorldEdit's timer, the server may take longer to stop: {}", e.toString());
        }
    }

    public static Path getConfigPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("agy-terminal.json");
    }

    public static String version() {
        return FabricLoader.getInstance().getModContainer(MOD_ID)
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse("dev");
    }

    /** Null while no server runs, like the other getters. */
    public static EventFeed getEvents() {
        return events;
    }

    public static RunningCalls getCalls() {
        return CALLS;
    }

    public static AutoNotifier getNotifier() {
        return notifier;
    }

    public static int getToolCount() {
        return tools == null ? 0 : tools.size();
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

    public static AgyUpdater getUpdater() {
        return updater;
    }
}
