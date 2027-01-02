package com.agy.mc.config;

import com.agy.mc.AgyTerminalMod;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class AgyConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public boolean mcpEnabled = true;
    public String mcpHost = "127.0.0.1";
    public int mcpPort = 25580;
    public String mcpAuthToken = "";

    /**
     * "local"  -> Minecraft server spawns agy directly via local Python PTY wrapper.
     * "bridge" -> Minecraft server connects to agy-mc-bridge.py (useful when MC server runs as user 'mc'
     *             while agy is authenticated under your personal Linux user).
     */
    public String agyMode = "local";
    public String agyCommand = "agy";
    public List<String> agyExtraArgs = new ArrayList<>();
    public String workspaceDir = "agy-workspace";

    /**
     * Automatically run `agy update` in the background (local mode; bridge mode uses bridge CLI flags).
     */
    public boolean autoUpdateAgy = true;

    /**
     * Hours between background `agy update` checks in local mode (0 = check once on server start).
     */
    public int autoUpdateIntervalHours = 6;

    /**
     * When true, each player's default workspace is isolated under <workspaceRoot>/players/<playerName>/.
     */
    public boolean isolatePlayerWorkspaces = true;

    /**
     * Named project presets selectable via `/agy project <alias>`.
     */
    public Map<String, String> projects = new LinkedHashMap<>();

    /**
     * Allowed root directories when switching by absolute path via `/agy project /path/to/dir`.
     */
    public List<String> allowedProjectRoots = new ArrayList<>();

    public String bridgeHost = "127.0.0.1";
    public int bridgePort = 25581;
    public String bridgeToken = "";

    public boolean requireOp = true;
    public int minPermissionLevel = 2;

    public boolean allowRunCommand = true;
    public int maxScanBlocks = 16384;
    /** Chunks one tool call may load from disk or generate; already loaded chunks are free. */
    public int maxUnloadedChunks = 32;

    public int defaultCols = 110;
    public int defaultRows = 30;

    /** Why the config file could not be read, or null. The terminal and MCP stay off while this is set. */
    public transient String loadError;

    public static AgyConfig load(Path configFile) {
        AgyConfig config = new AgyConfig();
        boolean dirty = false;

        if (Files.exists(configFile)) {
            try (Reader reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
                AgyConfig loaded = GSON.fromJson(reader, AgyConfig.class);
                if (loaded == null) {
                    throw new IOException("the file is empty");
                }
                config = loaded;
            } catch (Exception e) {
                // Saving defaults here would replace the tokens the bridge uses and drop every project.
                AgyTerminalMod.LOGGER.error("Config {} is broken and was left unchanged. Agy stays off until it is fixed "
                        + "and the server restarted.", configFile, e);
                config.loadError = String.valueOf(e.getMessage());
                return config;
            }
        } else {
            dirty = true;
        }

        if (config.mcpAuthToken == null || config.mcpAuthToken.isBlank()) {
            config.mcpAuthToken = generateToken(24);
            dirty = true;
        }
        if (config.bridgeToken == null || config.bridgeToken.isBlank()) {
            config.bridgeToken = generateToken(24);
            dirty = true;
        }
        if (config.agyExtraArgs == null) {
            config.agyExtraArgs = new ArrayList<>();
            dirty = true;
        }
        if (config.projects == null) {
            config.projects = new LinkedHashMap<>();
            dirty = true;
        }
        if (config.allowedProjectRoots == null) {
            config.allowedProjectRoots = new ArrayList<>();
            dirty = true;
        }
        if (config.agyMode == null || config.agyMode.isBlank()) {
            config.agyMode = "local";
            dirty = true;
        }
        if (config.agyCommand == null || config.agyCommand.isBlank()) {
            config.agyCommand = "agy";
            dirty = true;
        }
        if (config.workspaceDir == null || config.workspaceDir.isBlank()) {
            config.workspaceDir = "agy-workspace";
            dirty = true;
        }

        if (dirty) {
            config.save(configFile);
        }
        return config;
    }

    public void save(Path configFile) {
        try {
            Files.createDirectories(configFile.getParent());
            try (Writer writer = Files.newBufferedWriter(configFile, StandardCharsets.UTF_8)) {
                GSON.toJson(this, writer);
            }
        } catch (IOException e) {
            AgyTerminalMod.LOGGER.error("Failed to save config {}", configFile, e);
        }
    }

    public String getMcpUrl() {
        return "http://" + mcpHost + ":" + mcpPort + "/mcp";
    }

    private static String generateToken(int numBytes) {
        byte[] bytes = new byte[numBytes];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
