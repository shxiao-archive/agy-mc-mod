package com.agy.mc.mcp.tools;

import com.agy.mc.mcp.DirectMessages;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CommandTools extends ToolSet {
    public CommandTools(ToolEnv env) {
        super(env);
    }

    @Override
    public List<McpTool> tools() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool(
                "run_command",
                "Execute any Minecraft server command (e.g. 'time set day', 'weather clear', 'summon minecraft:pig ~ ~ ~') and return its output. Reports an error when the command fails. "
                        + "WorldEdit is the way to build more than a few blocks: '//pos1 x,y,z', '//pos2 x,y,z', then for example '//set stone', '//walls oak_planks', '//replace dirt grass_block', "
                        + "'//copy', '//paste', '//cyl', '//sphere', '//schem load <name>' (see list_schematics). '//undo' takes the last one back, including chest contents. Its limit per edit protects the world.",
                schema(Map.of(
                        "command", prop("string", "Minecraft command (with or without leading '/')"),
                        "asPlayer", prop("string", "Online player to run the command as, at their position. Omit to run it as the server console, or for WorldEdit commands (//...) as the player who owns this terminal.")
                ), List.of("command")),
                args -> runCommand(reqString(args, "command"), optString(args, "asPlayer"))
        ));
        tools.add(new McpTool(
                "send_chat_message",
                "Send a styled chat message to all players or a specific player.",
                schema(Map.of(
                        "message", prop("string", "Text message to display"),
                        "player", prop("string", "Optional target player name; omit to broadcast to all online players"),
                        "color", prop("string", "Optional color name (gold, aqua, green, red, yellow, white) or hex (#RRGGBB)")
                ), List.of("message")),
                args -> runOnServer(() -> toolSendChatMessage(args))
        ));
        tools.add(new McpTool(
                "send_title",
                "Display a Title, Subtitle, and/or ActionBar message on screen for a player or all players.",
                schema(Map.of(
                        "title", prop("string", "Main title text (optional)"),
                        "subtitle", prop("string", "Subtitle text (optional)"),
                        "actionbar", prop("string", "Action bar text above hotbar (optional)"),
                        "player", prop("string", "Optional target player name; omit for all players"),
                        "fadeIn", prop("integer", "Fade-in ticks (default 10)"),
                        "stay", prop("integer", "Stay ticks (default 70)"),
                        "fadeOut", prop("integer", "Fade-out ticks (default 20)")
                ), List.of()),
                args -> runOnServer(() -> toolSendTitle(args))
        ));
        tools.add(new McpTool(
                "give_item",
                "Give an item to a player using Minecraft's /give semantics (supports item components).",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "item", prop("string", "Item ID (e.g. minecraft:diamond_pickaxe or minecraft:oak_planks)"),
                        "count", prop("integer", "Item count (default 1)")
                ), List.of("item")),
                this::toolGiveItem
        ));
        return tools;
    }

    /** Some WorldEdit commands work on another thread, so their answer comes later. */
    private static final int LATE_ANSWER_MILLIS = 500;
    /** Schematics always answer, and a paste before the end of a load would build the old clipboard. */
    private static final int SCHEMATIC_MILLIS = 30_000;

    private ToolCallResult runCommand(String command, String asPlayer) {
        if (!config.allowRunCommand) {
            return ToolCallResult.error("run_command is disabled in config/agy-terminal.json.");
        }
        String line = command.trim().replaceFirst("^/", "");
        if (line.isEmpty()) {
            return ToolCallResult.error("Command cannot be empty.");
        }
        boolean worldEdit = line.startsWith("/");
        boolean byPlayer = worldEdit || asPlayer != null && !asPlayer.isBlank();
        UUID player = !byPlayer ? null : runOnServer(() -> {
            ServerPlayer p = resolvePlayer(asPlayer);
            if (p == null) {
                throw new IllegalArgumentException("Player is not online, so nothing was run: " + (asPlayer == null ? "pass asPlayer" : asPlayer));
            }
            return p.getUUID();
        });

        List<String> output = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean refused = new AtomicBoolean(); // WorldEdit reports success to the game even when it did nothing
        boolean succeeded;
        try (var direct = DirectMessages.listen(player, message -> {
            output.add(message.getString());
            if (worldEdit && isRed(message)) refused.set(true);
        })) {
            succeeded = runOnServer(() -> perform(line, player, output));
            if (byPlayer && succeeded) {
                long deadline = System.currentTimeMillis() + (line.matches("/schem(atic)?\\b.*") ? SCHEMATIC_MILLIS : LATE_ANSWER_MILLIS);
                while (isUnanswered(List.copyOf(output)) && System.currentTimeMillis() < deadline && sleep(50)) ;
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("success", succeeded && !refused.get());
        out.addProperty("command", "/" + line);
        JsonArray lines = new JsonArray();
        List.copyOf(output).forEach(lines::add);
        out.add("output", lines);
        return succeeded && !refused.get() ? ToolCallResult.json(out) : ToolCallResult.errorJson(out);
    }

    /** WorldEdit says "(Please wait... loading schematic.)" before the real answer. */
    static boolean isUnanswered(List<String> output) {
        return output.stream().allMatch(text -> text.startsWith("(Please wait"));
    }

    private boolean perform(String line, UUID player, List<String> output) {
        CommandSource capture = new CommandSource() {
            @Override
            public void sendSystemMessage(Component component) {
                output.add(component.getString());
            }

            @Override
            public boolean acceptsSuccess() {
                return true;
            }

            @Override
            public boolean acceptsFailure() {
                return true;
            }

            @Override
            public boolean shouldInformAdmins() {
                return false;
            }
        };
        CommandSourceStack base = server.createCommandSourceStack();
        if (player != null) {
            ServerPlayer p = server.getPlayerList().getPlayer(player);
            if (p == null) throw new IllegalArgumentException("The player left, so nothing was run.");
            base = p.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS);
        }
        AtomicBoolean succeeded = new AtomicBoolean(); // stays false for unknown commands and when no target matched
        server.getCommands().performPrefixedCommand(base.withSource(capture).withCallback((success, result) -> {
            if (success) succeeded.set(true);
        }), "/" + line);
        return succeeded.get();
    }

    /** Whether the text starts in red, as error messages do. */
    static boolean isRed(Component message) {
        return message.visit((style, text) -> text.isBlank() ? Optional.empty() : Optional.of(TextColor.fromLegacyFormat(ChatFormatting.RED).equals(style.getColor())),
                Style.EMPTY).orElse(false);
    }

    private ToolCallResult toolSendChatMessage(JsonObject args) {
        String message = reqString(args, "message");
        String playerName = optString(args, "player");
        String colorName = optString(args, "color");

        Component comp = Component.literal(message).setStyle(parseStyleColor(colorName));
        int delivered = 0;
        if (playerName != null && !playerName.isBlank()) {
            ServerPlayer target = resolvePlayer(playerName);
            if (target == null) {
                return ToolCallResult.error("Player not found: " + playerName);
            }
            target.sendSystemMessage(comp);
            delivered = 1;
        } else {
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                p.sendSystemMessage(comp);
                delivered++;
            }
        }

        JsonObject out = new JsonObject();
        out.addProperty("deliveredTo", delivered);
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolSendTitle(JsonObject args) {
        String title = optString(args, "title");
        String subtitle = optString(args, "subtitle");
        String actionbar = optString(args, "actionbar");
        String playerName = optString(args, "player");
        int fadeIn = optInt(args, "fadeIn", 10);
        int stay = optInt(args, "stay", 70);
        int fadeOut = optInt(args, "fadeOut", 20);

        List<ServerPlayer> targets;
        if (playerName != null && !playerName.isBlank()) {
            ServerPlayer p = resolvePlayer(playerName);
            if (p == null) {
                return ToolCallResult.error("Player not found: " + playerName);
            }
            targets = List.of(p);
        } else {
            targets = server.getPlayerList().getPlayers();
        }

        for (ServerPlayer p : targets) {
            if (title != null || subtitle != null) {
                p.connection.send(new ClientboundSetTitlesAnimationPacket(fadeIn, stay, fadeOut));
                if (title != null) {
                    p.connection.send(new ClientboundSetTitleTextPacket(Component.literal(title)));
                }
                if (subtitle != null) {
                    p.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal(subtitle)));
                }
            }
            if (actionbar != null) {
                p.connection.send(new ClientboundSetActionBarTextPacket(Component.literal(actionbar)));
            }
        }

        JsonObject out = new JsonObject();
        out.addProperty("deliveredTo", targets.size());
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolGiveItem(JsonObject args) {
        String item = reqString(args, "item").trim();
        return runCommand("give " + playerName(args) + " " + item + " " + Math.max(1, optInt(args, "count", 1)), null);
    }

    private static Style parseStyleColor(String colorName) {
        if (colorName == null || colorName.isBlank()) {
            return Style.EMPTY;
        }
        var parsed = TextColor.parseColor(colorName.trim());
        return parsed.result().map(Style.EMPTY::withColor).orElse(Style.EMPTY);
    }
}
