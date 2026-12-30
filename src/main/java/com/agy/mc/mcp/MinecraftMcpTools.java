package com.agy.mc.mcp;

import com.agy.mc.AgyTerminalMod;
import com.agy.mc.config.AgyConfig;
import com.agy.mc.network.TerminalPayloads;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class MinecraftMcpTools {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final int MAX_UNDO_HISTORY = 20;

    /** Below the 60 s after which agy gives up on a tool call. */
    private static final int MAX_WALK_SECONDS = 45;
    /** Player whose terminal sent the current call, or null. */
    private static final ScopedValue<String> CALLER = ScopedValue.newInstance();

    /** @param blockEntity what the block held (chest contents, sign text), or null if the build left that in place */
    private record BlockSnapshot(ResourceKey<Level> dimension, BlockPos pos, BlockState previousState, CompoundTag blockEntity) {}

    private record Placement(BlockPos pos, BlockState state) {}

    private record Original(BlockState state, BlockEntity entity, CompoundTag contents) {}

    private final MinecraftServer server;
    private final AgyConfig config;
    private final Map<String, Deque<List<BlockSnapshot>>> undoStacks = new HashMap<>();

    public MinecraftMcpTools(MinecraftServer server, AgyConfig config) {
        this.server = server;
        this.config = config;
    }

    public JsonArray listTools() {
        JsonArray tools = new JsonArray();

        tools.add(toolDef(
                "get_server_status",
                "Get Minecraft server status: online players, TPS/MSPT, world time, weather, difficulty, and dimensions.",
                schema(Map.of(), List.of())
        ));

        tools.add(toolDef(
                "get_player_info",
                "Get detailed info for a player: position, facing direction, dimension, health, food, gamemode, held item, inventory, and the block they are looking at.",
                schema(Map.of(
                        "player", prop("string", "Player username. Optional; defaults to the player who owns this terminal.")
                ), List.of())
        ));

        tools.add(toolDef(
                "get_block_at",
                "Read the exact block ID and blockstate properties at a specific (x, y, z) coordinate.",
                schema(Map.of(
                        "x", prop("integer", "Block X coordinate"),
                        "y", prop("integer", "Block Y coordinate"),
                        "z", prop("integer", "Block Z coordinate"),
                        "dimension", prop("string", "Dimension ID, e.g. minecraft:overworld, minecraft:the_nether, minecraft:the_end. Defaults to where the player who owns this terminal is.")
                ), List.of("x", "y", "z"))
        ));

        tools.add(toolDef(
                "get_blocks_in_area",
                "Scan a 3D box from (x1,y1,z1) to (x2,y2,z2) and return block counts plus optional non-air block coordinates.",
                schema(Map.of(
                        "x1", prop("integer", "Corner 1 X"),
                        "y1", prop("integer", "Corner 1 Y"),
                        "z1", prop("integer", "Corner 1 Z"),
                        "x2", prop("integer", "Corner 2 X"),
                        "y2", prop("integer", "Corner 2 Y"),
                        "z2", prop("integer", "Corner 2 Z"),
                        "dimension", prop("string", "Optional dimension ID"),
                        "includeCoordinates", prop("boolean", "If true, include coordinates of non-air blocks (up to 500 entries). Default false.")
                ), List.of("x1", "y1", "z1", "x2", "y2", "z2"))
        ));

        tools.add(toolDef(
                "get_nearby_entities",
                "List entities (players, mobs, items, etc.) within a radius around a coordinate or a player.",
                schema(Map.of(
                        "player", prop("string", "Center around this player (alternative to x/y/z; defaults to the player who owns this terminal)"),
                        "x", prop("number", "Center X (if player not specified)"),
                        "y", prop("number", "Center Y (if player not specified)"),
                        "z", prop("number", "Center Z (if player not specified)"),
                        "radius", prop("number", "Search radius in blocks (default 24, max 128)"),
                        "dimension", prop("string", "Optional dimension ID")
                ), List.of())
        ));

        tools.add(toolDef(
                "set_block",
                "Place a single block at (x, y, z). Supports full blockstate syntax like minecraft:oak_stairs[facing=north]. Recorded in undo stack.",
                schema(Map.of(
                        "x", prop("integer", "Block X"),
                        "y", prop("integer", "Block Y"),
                        "z", prop("integer", "Block Z"),
                        "block", prop("string", "Block ID/state, e.g. minecraft:stone or minecraft:oak_log[axis=y]"),
                        "dimension", prop("string", "Optional dimension ID")
                ), List.of("x", "y", "z", "block"))
        ));

        tools.add(toolDef(
                "fill_blocks",
                "Fill a 3D region (x1,y1,z1)..(x2,y2,z2) with a block. Modes: replace, keep, hollow, outline, replace_filter. Recorded in undo stack.",
                schema(Map.of(
                        "x1", prop("integer", "Corner 1 X"),
                        "y1", prop("integer", "Corner 1 Y"),
                        "z1", prop("integer", "Corner 1 Z"),
                        "x2", prop("integer", "Corner 2 X"),
                        "y2", prop("integer", "Corner 2 Y"),
                        "z2", prop("integer", "Corner 2 Z"),
                        "block", prop("string", "Block ID/state to place"),
                        "mode", prop("string", "One of: replace (default), keep, hollow, outline, replace_filter"),
                        "filterBlock", prop("string", "Block ID to match when mode is replace_filter (e.g. minecraft:dirt)"),
                        "dimension", prop("string", "Optional dimension ID")
                ), List.of("x1", "y1", "z1", "x2", "y2", "z2", "block"))
        ));

        JsonObject blockEntrySchema = schema(Map.of(
                "x", prop("integer", "X (or offset from originX)"),
                "y", prop("integer", "Y (or offset from originY)"),
                "z", prop("integer", "Z (or offset from originZ)"),
                "block", prop("string", "Block ID/state")
        ), List.of("x", "y", "z", "block"));
        JsonObject blocksArrayProp = new JsonObject();
        blocksArrayProp.addProperty("type", "array");
        blocksArrayProp.addProperty("description", "List of blocks to place in one batch.");
        blocksArrayProp.add("items", blockEntrySchema);

        Map<String, JsonObject> buildProps = new LinkedHashMap<>();
        buildProps.put("blocks", blocksArrayProp);
        buildProps.put("originX", prop("integer", "Optional origin X added to every block's x (default 0)"));
        buildProps.put("originY", prop("integer", "Optional origin Y added to every block's y (default 0)"));
        buildProps.put("originZ", prop("integer", "Optional origin Z added to every block's z (default 0)"));
        buildProps.put("dimension", prop("string", "Optional dimension ID"));
        tools.add(toolDef(
                "build_structure",
                "Batch-place multiple blocks in one operation. Everything is checked first, so an invalid entry places nothing (recorded as a single undoable step). Best tool for building houses, bridges, statues, redstone, etc.",
                schema(buildProps, List.of("blocks"))
        ));

        tools.add(toolDef(
                "undo_last_build",
                "Revert this player's most recent set_block, fill_blocks, or build_structure operation, including chest contents it replaced.",
                schema(Map.of(), List.of())
        ));

        tools.add(toolDef(
                "run_command",
                "Execute any Minecraft server command (e.g. 'time set day', 'weather clear', 'summon minecraft:pig ~ ~ ~') and return its output. Reports an error when the command fails.",
                schema(Map.of(
                        "command", prop("string", "Minecraft command (with or without leading '/')"),
                        "asPlayer", prop("string", "Online player to run the command as, at their position. Omit to run it as the server console.")
                ), List.of("command"))
        ));

        tools.add(toolDef(
                "send_chat_message",
                "Send a styled chat message to all players or a specific player.",
                schema(Map.of(
                        "message", prop("string", "Text message to display"),
                        "player", prop("string", "Optional target player name; omit to broadcast to all online players"),
                        "color", prop("string", "Optional color name (gold, aqua, green, red, yellow, white) or hex (#RRGGBB)")
                ), List.of("message"))
        ));

        tools.add(toolDef(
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
                ), List.of())
        ));

        tools.add(toolDef(
                "teleport_player",
                "Teleport a player to target coordinates (and optional dimension/rotation).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "x", prop("number", "Target X"),
                        "y", prop("number", "Target Y"),
                        "z", prop("number", "Target Z"),
                        "dimension", prop("string", "Optional target dimension ID"),
                        "yaw", prop("number", "Optional yaw rotation"),
                        "pitch", prop("number", "Optional pitch rotation")
                ), List.of("x", "y", "z"))
        ));

        tools.add(toolDef(
                "give_item",
                "Give an item to a player using Minecraft's /give semantics (supports item components).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "item", prop("string", "Item ID (e.g. minecraft:diamond_pickaxe or minecraft:oak_planks)"),
                        "count", prop("integer", "Item count (default 1)")
                ), List.of("item"))
        ));

        // ======================== Player Character Control Tools ========================

        tools.add(toolDef(
                "walk_to",
                "Navigate the player character to (x, y, z) using 3D A* pathfinding around walls, trees, hills, and hazards and through doors and fence gates, waiting until arrival by default.",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "x", prop("number", "Destination X"),
                        "y", prop("number", "Destination Y (optional, defaults to current player Y)"),
                        "z", prop("number", "Destination Z"),
                        "sprint", prop("boolean", "Sprint on open stretches (default true)"),
                        "sneak", prop("boolean", "Sneak while walking (default false)"),
                        "maxSeconds", prop("number", "Maximum travel duration in seconds (default 20, max " + MAX_WALK_SECONDS + ")"),
                        "tolerance", prop("number", "Arrival distance in blocks (default 1.5)"),
                        "waitForArrival", prop("boolean", "Wait until the player arrives or gets blocked and return final position (default true)")
                ), List.of("x", "z"))
        ));

        tools.add(toolDef(
                "move_player",
                "Directly control player character movement keys (forward/backward/left/right/jump/sneak/sprint) for a duration in ticks (20 ticks = 1 second).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "forward", prop("boolean", "Hold W / forward"),
                        "backward", prop("boolean", "Hold S / backward"),
                        "left", prop("boolean", "Hold A / strafe left"),
                        "right", prop("boolean", "Hold D / strafe right"),
                        "jump", prop("boolean", "Hold Space / jump"),
                        "sneak", prop("boolean", "Hold Shift / sneak"),
                        "sprint", prop("boolean", "Hold Sprint"),
                        "durationTicks", prop("integer", "How many ticks to hold (20 ticks = 1s, default 20, max 600)"),
                        "waitForCompletion", prop("boolean", "Wait until movement finishes and return final coordinates (default true for <= 10s)")
                ), List.of())
        ));

        tools.add(toolDef(
                "stop_player_control",
                "Immediately stop any active AI movement/walking autopilot on the player character and release all keys.",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)")
                ), List.of())
        ));

        tools.add(toolDef(
                "look_at",
                "Turn the player character's head/camera to look at a coordinate (x,y,z), a nearby entity, or explicit (yaw, pitch).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "x", prop("number", "Target look-at X"),
                        "y", prop("number", "Target look-at Y"),
                        "z", prop("number", "Target look-at Z"),
                        "yaw", prop("number", "Explicit yaw angle (alternative to x/y/z)"),
                        "pitch", prop("number", "Explicit pitch angle -90..90 (alternative to x/y/z)")
                ), List.of())
        ));

        tools.add(toolDef(
                "select_hotbar_slot",
                "Switch the player's held item by hotbar slot index (0-8) or by item ID (searches hotbar/inventory and equips it).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "slot", prop("integer", "Hotbar slot 0..8"),
                        "item", prop("string", "Item ID to find and equip (e.g. minecraft:diamond_pickaxe)")
                ), List.of())
        ));

        tools.add(toolDef(
                "mine_block",
                "Make the player face, swing arm, and break/mine a block at (x,y,z) (or the block they are currently looking at).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "x", prop("integer", "Optional block X (defaults to looking-at block)"),
                        "y", prop("integer", "Optional block Y"),
                        "z", prop("integer", "Optional block Z")
                ), List.of())
        ));

        tools.add(toolDef(
                "use_item",
                "Make the player right-click use their held item (in air, or on a block at x,y,z to open doors/chests, flip levers, place blocks, etc.).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "x", prop("integer", "Optional target block X"),
                        "y", prop("integer", "Optional target block Y"),
                        "z", prop("integer", "Optional target block Z"),
                        "face", prop("string", "Block face: up (default), down, north, south, east, west"),
                        "offhand", prop("boolean", "Use offhand instead of main hand (default false)")
                ), List.of())
        ));

        tools.add(toolDef(
                "attack_entity",
                "Make the player face, swing arm, and attack an entity by UUID, entity type (e.g. minecraft:zombie), or the nearest living entity within range.",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "uuid", prop("string", "Optional exact entity UUID"),
                        "entityType", prop("string", "Optional entity type filter (e.g. minecraft:zombie)"),
                        "maxRange", prop("number", "Search reach in blocks (default 6.0, max 16.0)")
                ), List.of())
        ));

        tools.add(toolDef(
                "drop_item",
                "Make the player drop their currently held item (single item or entire stack).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "dropAll", prop("boolean", "If true, drop the full stack; otherwise drop 1 item (default false)")
                ), List.of())
        ));

        // ======================== Carpet ActionPack & Mineflayer-Inspired Tools ========================

        tools.add(toolDef(
                "player_action",
                "Carpet ActionPack-style sustained/periodic action engine for the player: run attack, use, jump, sneak, or sprint in 'once', 'continuous', 'interval' (every N ticks), or 'stop' mode.",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "action", prop("string", "Action name: attack, use, jump, sneak, sprint, or all (for stop)"),
                        "trigger", prop("string", "Trigger mode: once, continuous, interval, or stop"),
                        "intervalTicks", prop("integer", "Ticks between triggers when trigger='interval' (e.g. 12 for sword cooldown, default 12)"),
                        "durationTicks", prop("integer", "Optional auto-stop duration in ticks (20 ticks = 1s; omit or 0 for continuous until stopped)")
                ), List.of("action", "trigger"))
        ));

        tools.add(toolDef(
                "follow_entity",
                "Continuously track and follow a player or entity (by targetPlayer, uuid, or entityType) while auto-jumping over ledges and water.",
                schema(Map.of(
                        "player", prop("string", "Player who will follow (defaults to the player who owns this terminal)"),
                        "targetPlayer", prop("string", "Name of another player to follow"),
                        "uuid", prop("string", "Entity UUID to follow"),
                        "entityType", prop("string", "Nearest entity type to follow (e.g. minecraft:wolf, minecraft:villager)"),
                        "distance", prop("number", "Follow stop distance in blocks (default 2.5)"),
                        "sprint", prop("boolean", "Sprint when far behind (default true)"),
                        "durationSeconds", prop("number", "Max follow duration in seconds (default 60, max 600)")
                ), List.of())
        ));

        tools.add(toolDef(
                "find_blocks",
                "Mineflayer-style block radar: search around the player or coordinates for blocks matching an exact ID or keyword (e.g. 'diamond_ore', 'oak_log', 'chest') sorted by nearest distance.",
                schema(Map.of(
                        "block", prop("string", "Exact block ID (minecraft:oak_log) or substring keyword (e.g. 'ore', 'log', 'chest')"),
                        "player", prop("string", "Center around this player (defaults to the player who owns this terminal)"),
                        "x", prop("integer", "Optional center X"),
                        "y", prop("integer", "Optional center Y"),
                        "z", prop("integer", "Optional center Z"),
                        "radius", prop("integer", "Search radius in blocks (default 16, max 32)"),
                        "maxResults", prop("integer", "Maximum matches to return (default 20, max 100)"),
                        "dimension", prop("string", "Optional dimension ID")
                ), List.of("block"))
        ));

        tools.add(toolDef(
                "eat_food",
                "Automatically find edible food in the player's hotbar/inventory, equip it, and hold right-click until eaten.",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "item", prop("string", "Optional preferred food item ID (e.g. minecraft:cooked_beef); omits to pick best nutrition food")
                ), List.of())
        ));

        tools.add(toolDef(
                "swap_hands",
                "Swap the player's main-hand and off-hand items (same as pressing F).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)")
                ), List.of())
        ));

        tools.add(toolDef(
                "interact_entity",
                "Turn toward and right-click interact with an entity (villager trade, feed animals, shear sheep, milk cow, tame, etc.).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "uuid", prop("string", "Optional exact entity UUID"),
                        "entityType", prop("string", "Optional entity type (e.g. minecraft:villager, minecraft:sheep)"),
                        "maxRange", prop("number", "Max reach in blocks (default 6.0)"),
                        "offhand", prop("boolean", "Interact with offhand instead of main hand (default false)")
                ), List.of())
        ));

        tools.add(toolDef(
                "mount_entity",
                "Mount/ride a nearby vehicle or ridable mob (boat, minecart, horse, camel, donkey, pig, strider).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "uuid", prop("string", "Optional exact entity UUID"),
                        "entityType", prop("string", "Optional entity type filter (e.g. minecraft:oak_boat, minecraft:minecart, minecraft:horse)"),
                        "maxRange", prop("number", "Search radius in blocks (default 6.0)")
                ), List.of())
        ));

        tools.add(toolDef(
                "dismount",
                "Make the player dismount from their current vehicle or mount.",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)")
                ), List.of())
        ));

        tools.add(toolDef(
                "move_inventory_item",
                "Move or swap items between inventory slots (0-8 hotbar, 9-35 main inventory, or named slots: offhand, head, chest, legs, feet).",
                schema(Map.of(
                        "player", prop("string", "Target player username (defaults to the player who owns this terminal)"),
                        "fromSlot", prop("string", "Source slot: '0'..'35', 'offhand', 'head', 'chest', 'legs', or 'feet'"),
                        "toSlot", prop("string", "Destination slot: '0'..'35', 'offhand', 'head', 'chest', 'legs', or 'feet'")
                ), List.of("fromSlot", "toSlot"))
        ));

        return tools;
    }

    public ToolCallResult callTool(String name, JsonObject args, String caller) {
        try {
            return ScopedValue.where(CALLER, caller).call(() -> dispatch(name, args));
        } catch (IllegalArgumentException e) {
            return ToolCallResult.error(e.getMessage());
        } catch (Exception e) {
            AgyTerminalMod.LOGGER.warn("MCP tool {} failed", name, e);
            return ToolCallResult.error("Tool execution failed: " + e.getMessage());
        }
    }

    private ToolCallResult dispatch(String name, JsonObject args) {
        return switch (name) {
            case "get_server_status" -> runOnServer(() -> toolServerStatus());
            case "get_player_info" -> runOnServer(() -> toolPlayerInfo(args));
            case "get_block_at" -> runOnServer(() -> toolGetBlockAt(args));
            case "get_blocks_in_area" -> runOnServer(() -> toolGetBlocksInArea(args));
            case "get_nearby_entities" -> runOnServer(() -> toolGetNearbyEntities(args));
            case "set_block" -> runOnServer(() -> toolSetBlock(args));
            case "fill_blocks" -> runOnServer(() -> toolFillBlocks(args));
            case "build_structure" -> runOnServer(() -> toolBuildStructure(args));
            case "undo_last_build" -> runOnServer(() -> toolUndoLastBuild());
            case "run_command" -> runOnServer(() -> toolRunCommand(args));
            case "send_chat_message" -> runOnServer(() -> toolSendChatMessage(args));
            case "send_title" -> runOnServer(() -> toolSendTitle(args));
            case "teleport_player" -> runOnServer(() -> toolTeleportPlayer(args));
            case "give_item" -> runOnServer(() -> toolGiveItem(args));
            case "walk_to" -> toolWalkToBlocking(args);
            case "move_player" -> toolMovePlayerBlocking(args);
            case "stop_player_control" -> runOnServer(() -> toolStopPlayerControl(args));
            case "look_at" -> runOnServer(() -> toolLookAt(args));
            case "select_hotbar_slot" -> runOnServer(() -> toolSelectHotbarSlot(args));
            case "mine_block" -> toolMineBlockSmart(args);
            case "use_item" -> runOnServer(() -> toolUseItem(args));
            case "attack_entity" -> toolAttackEntitySmart(args);
            case "drop_item" -> runOnServer(() -> toolDropItem(args));
            case "player_action" -> runOnServer(() -> toolPlayerAction(args));
            case "follow_entity" -> runOnServer(() -> toolFollowEntity(args));
            case "find_blocks" -> runOnServer(() -> toolFindBlocks(args));
            case "eat_food" -> toolEatFoodBlocking(args);
            case "swap_hands" -> runOnServer(() -> toolSwapHands(args));
            case "interact_entity" -> toolInteractEntitySmart(args);
            case "mount_entity" -> runOnServer(() -> toolMountEntity(args));
            case "dismount" -> runOnServer(() -> toolDismount(args));
            case "move_inventory_item" -> runOnServer(() -> toolMoveInventoryItem(args));
            default -> ToolCallResult.error("Unknown tool: " + name);
        };
    }

    private static String caller() {
        return CALLER.isBound() ? CALLER.get() : null;
    }

    private <T> T runOnServer(Supplier<T> task) {
        return server.isSameThread() ? task.get() : runOn(server, task, 15, 30);
    }

    /**
     * Runs a task on the executor's thread and waits for it. A task that has not started after startSeconds never runs,
     * so a call reported as cancelled cannot change the world later.
     */
    static <T> T runOn(Executor executor, Supplier<T> task, long startSeconds, long finishSeconds) {
        String caller = caller();
        AtomicBoolean claimed = new AtomicBoolean(); // by the task when it starts, or by us when we give up
        CompletableFuture<T> future = new CompletableFuture<>();
        executor.execute(() -> {
            if (!claimed.compareAndSet(false, true)) return;
            try {
                future.complete(ScopedValue.where(CALLER, caller).call(task::get));
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        try {
            try {
                return future.get(startSeconds, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                if (claimed.compareAndSet(false, true)) {
                    throw new IllegalStateException("The Minecraft server is too busy. The action was cancelled and changed nothing.");
                }
                return future.get(finishSeconds, TimeUnit.SECONDS);
            }
        } catch (TimeoutException e) {
            throw new IllegalStateException("The action is still running on the Minecraft server. Check the result before trying again.");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            claimed.set(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the Minecraft server.");
        }
    }

    private ToolCallResult toolServerStatus() {
        JsonObject out = new JsonObject();
        out.addProperty("minecraftVersion", server.getServerVersion());
        out.addProperty("tickCount", server.getTickCount());
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
        double tps = mspt <= 50.0 ? 20.0 : Math.min(20.0, 1000.0 / mspt);
        out.addProperty("mspt", Math.round(mspt * 100.0) / 100.0);
        out.addProperty("tps", Math.round(tps * 100.0) / 100.0);

        ServerLevel overworld = server.overworld();
        long dayTime = overworld.getOverworldClockTime();
        out.addProperty("dayTime", dayTime);
        out.addProperty("dayNumber", dayTime / 24000L);
        out.addProperty("raining", overworld.isRaining());
        out.addProperty("thundering", overworld.isThundering());
        out.addProperty("difficulty", overworld.getDifficulty().getSerializedName());

        JsonArray players = new JsonArray();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            JsonObject po = new JsonObject();
            po.addProperty("name", p.getName().getString());
            po.addProperty("dimension", p.level().dimension().identifier().toString());
            po.addProperty("x", Math.round(p.getX() * 100.0) / 100.0);
            po.addProperty("y", Math.round(p.getY() * 100.0) / 100.0);
            po.addProperty("z", Math.round(p.getZ() * 100.0) / 100.0);
            po.addProperty("gamemode", p.gameMode().getName());
            players.add(po);
        }
        out.add("onlinePlayers", players);

        JsonArray dims = new JsonArray();
        for (ServerLevel lvl : server.getAllLevels()) {
            dims.add(lvl.dimension().identifier().toString());
        }
        out.add("dimensions", dims);
        out.addProperty("undoStackDepth", undoStack().size());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolPlayerInfo(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) {
            return ToolCallResult.error("No matching online player found.");
        }
        JsonObject out = new JsonObject();
        out.addProperty("name", player.getName().getString());
        out.addProperty("uuid", player.getStringUUID());
        out.addProperty("dimension", player.level().dimension().identifier().toString());
        out.addProperty("gamemode", player.gameMode().getName());

        JsonObject pos = new JsonObject();
        pos.addProperty("x", Math.round(player.getX() * 100.0) / 100.0);
        pos.addProperty("y", Math.round(player.getY() * 100.0) / 100.0);
        pos.addProperty("z", Math.round(player.getZ() * 100.0) / 100.0);
        pos.addProperty("blockX", player.getBlockX());
        pos.addProperty("blockY", player.getBlockY());
        pos.addProperty("blockZ", player.getBlockZ());
        out.add("position", pos);

        JsonObject rot = new JsonObject();
        rot.addProperty("yaw", Math.round(player.getYRot() * 10.0) / 10.0);
        rot.addProperty("pitch", Math.round(player.getXRot() * 10.0) / 10.0);
        rot.addProperty("facing", player.getDirection().getName());
        out.add("rotation", rot);

        out.addProperty("health", player.getHealth());
        out.addProperty("maxHealth", player.getMaxHealth());
        out.addProperty("foodLevel", player.getFoodData().getFoodLevel());
        out.addProperty("experienceLevel", player.experienceLevel);

        // Raycast looking-at block (up to 64 blocks)
        Vec3 eye = player.getEyePosition();
        Vec3 look = player.getLookAngle();
        BlockHitResult hit = player.level().clip(new ClipContext(
                eye,
                eye.add(look.scale(64.0)),
                ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE,
                player
        ));
        if (hit.getType() == HitResult.Type.BLOCK) {
            BlockPos bp = hit.getBlockPos();
            JsonObject target = new JsonObject();
            target.addProperty("x", bp.getX());
            target.addProperty("y", bp.getY());
            target.addProperty("z", bp.getZ());
            target.addProperty("face", hit.getDirection().getName());
            target.addProperty("block", BlockStateParser.serialize(player.level().getBlockState(bp)));
            out.add("lookingAt", target);
        }

        // Held item + non-empty inventory
        Inventory inv = player.getInventory();
        out.addProperty("selectedHotbarSlot", inv.getSelectedSlot());
        ItemStack held = inv.getSelectedItem();
        out.addProperty("heldItem", held.isEmpty() ? "empty" : BuiltInRegistries.ITEM.getKey(held.getItem()) + " x" + held.getCount());

        JsonArray items = new JsonArray();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty()) {
                JsonObject item = new JsonObject();
                item.addProperty("slot", i);
                item.addProperty("id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                item.addProperty("count", stack.getCount());
                items.add(item);
            }
        }
        out.add("inventory", items);

        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolGetBlockAt(JsonObject args) {
        ServerLevel level = resolveLevel(optString(args, "dimension"));
        int x = reqInt(args, "x");
        int y = reqInt(args, "y");
        int z = reqInt(args, "z");
        BlockPos pos = new BlockPos(x, y, z);
        requireInWorld(level, pos);
        BlockState state = level.getBlockState(pos);

        JsonObject out = new JsonObject();
        out.addProperty("dimension", level.dimension().identifier().toString());
        out.addProperty("x", x);
        out.addProperty("y", y);
        out.addProperty("z", z);
        out.addProperty("block", BlockStateParser.serialize(state));
        out.addProperty("isAir", state.isAir());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolGetBlocksInArea(JsonObject args) {
        ServerLevel level = resolveLevel(optString(args, "dimension"));
        int x1 = reqInt(args, "x1"), y1 = reqInt(args, "y1"), z1 = reqInt(args, "z1");
        int x2 = reqInt(args, "x2"), y2 = reqInt(args, "y2"), z2 = reqInt(args, "z2");
        boolean includeCoords = optBool(args, "includeCoordinates", false);

        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);

        long volume = volume(minX, minY, minZ, maxX, maxY, maxZ);
        if (volume > config.maxScanBlocks) {
            return ToolCallResult.error("Area volume " + volume + " exceeds maxScanBlocks (" + config.maxScanBlocks + ").");
        }
        requireBoxUsable(level, minX, minY, minZ, maxX, maxY, maxZ);

        Map<String, Integer> counts = new LinkedHashMap<>();
        JsonArray coords = new JsonArray();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    cursor.set(x, y, z);
                    BlockState state = level.getBlockState(cursor);
                    String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                    counts.merge(id, 1, Integer::sum);
                    if (includeCoords && !state.isAir() && coords.size() < 500) {
                        JsonObject b = new JsonObject();
                        b.addProperty("x", x);
                        b.addProperty("y", y);
                        b.addProperty("z", z);
                        b.addProperty("block", BlockStateParser.serialize(state));
                        coords.add(b);
                    }
                }
            }
        }

        JsonObject out = new JsonObject();
        out.addProperty("dimension", level.dimension().identifier().toString());
        out.addProperty("volume", volume);
        JsonObject palette = new JsonObject();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(e -> palette.addProperty(e.getKey(), e.getValue()));
        out.add("blockCounts", palette);
        if (includeCoords) {
            out.add("nonAirBlocks", coords);
        }
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolGetNearbyEntities(JsonObject args) {
        ServerLevel level;
        double cx, cy, cz;
        String playerName = optString(args, "player");
        if (playerName != null && !playerName.isBlank()) {
            ServerPlayer p = resolvePlayer(playerName);
            if (p == null) {
                return ToolCallResult.error("Player not found: " + playerName);
            }
            level = p.level();
            cx = p.getX();
            cy = p.getY();
            cz = p.getZ();
        } else if (args.has("x") && args.has("y") && args.has("z")) {
            level = resolveLevel(optString(args, "dimension"));
            cx = args.get("x").getAsDouble();
            cy = args.get("y").getAsDouble();
            cz = args.get("z").getAsDouble();
        } else {
            ServerPlayer p = resolvePlayer(null);
            if (p == null) {
                return ToolCallResult.error("Provide x/y/z coordinates or have a player online.");
            }
            level = p.level();
            cx = p.getX();
            cy = p.getY();
            cz = p.getZ();
        }

        double radius = Math.max(1.0, Math.min(128.0, optDouble(args, "radius", 24.0)));
        AABB box = new AABB(cx - radius, cy - radius, cz - radius, cx + radius, cy + radius, cz + radius);
        List<Entity> entities = level.getEntities((Entity) null, box, e -> true);
        entities.sort(Comparator.comparingDouble(e -> e.distanceToSqr(cx, cy, cz)));

        JsonArray list = new JsonArray();
        int limit = Math.min(entities.size(), 100);
        for (int i = 0; i < limit; i++) {
            Entity e = entities.get(i);
            JsonObject eo = new JsonObject();
            eo.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString());
            eo.addProperty("name", e.getName().getString());
            eo.addProperty("uuid", e.getStringUUID());
            eo.addProperty("x", Math.round(e.getX() * 100.0) / 100.0);
            eo.addProperty("y", Math.round(e.getY() * 100.0) / 100.0);
            eo.addProperty("z", Math.round(e.getZ() * 100.0) / 100.0);
            eo.addProperty("distance", Math.round(Math.sqrt(e.distanceToSqr(cx, cy, cz)) * 100.0) / 100.0);
            if (e instanceof LivingEntity living) {
                eo.addProperty("health", living.getHealth());
                eo.addProperty("maxHealth", living.getMaxHealth());
            }
            list.add(eo);
        }

        JsonObject out = new JsonObject();
        out.addProperty("dimension", level.dimension().identifier().toString());
        out.addProperty("totalFound", entities.size());
        out.add("entities", list);
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolSetBlock(JsonObject args) {
        ServerLevel level = resolveLevel(optString(args, "dimension"));
        int x = reqInt(args, "x");
        int y = reqInt(args, "y");
        int z = reqInt(args, "z");
        String blockStr = reqString(args, "block");
        BlockState targetState = parseBlockState(level, blockStr);

        BlockPos pos = new BlockPos(x, y, z);
        requireInWorld(level, pos);
        BlockState prev = level.getBlockState(pos);

        JsonObject out = new JsonObject();
        placeBlocks(level, List.of(new Placement(pos, targetState)), Block.UPDATE_ALL, out);
        out.addProperty("dimension", level.dimension().identifier().toString());
        out.addProperty("placed", BlockStateParser.serialize(targetState));
        out.addProperty("previous", BlockStateParser.serialize(prev));
        out.addProperty("x", x);
        out.addProperty("y", y);
        out.addProperty("z", z);
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolFillBlocks(JsonObject args) {
        ServerLevel level = resolveLevel(optString(args, "dimension"));
        int x1 = reqInt(args, "x1"), y1 = reqInt(args, "y1"), z1 = reqInt(args, "z1");
        int x2 = reqInt(args, "x2"), y2 = reqInt(args, "y2"), z2 = reqInt(args, "z2");
        String blockStr = reqString(args, "block");
        String mode = optString(args, "mode");
        if (mode == null || mode.isBlank()) mode = "replace";
        String filterStr = optString(args, "filterBlock");

        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);

        long volume = volume(minX, minY, minZ, maxX, maxY, maxZ);
        if (volume > config.maxFillBlocks) {
            return ToolCallResult.error("Region volume " + volume + " exceeds maxFillBlocks (" + config.maxFillBlocks + ").");
        }
        requireBoxUsable(level, minX, minY, minZ, maxX, maxY, maxZ);

        BlockState targetState = parseBlockState(level, blockStr);
        Block filterBlock = null;
        if ("replace_filter".equalsIgnoreCase(mode)) {
            if (filterStr == null || filterStr.isBlank()) {
                return ToolCallResult.error("filterBlock is required when mode is 'replace_filter'.");
            }
            filterBlock = parseBlockState(level, filterStr).getBlock();
        }
        BlockState airState = Blocks.AIR.defaultBlockState();

        List<Placement> placements = new ArrayList<>();
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    boolean onShell = (x == minX || x == maxX || y == minY || y == maxY || z == minZ || z == maxZ);
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState prev = level.getBlockState(pos);
                    BlockState toSet = null;

                    switch (mode.toLowerCase()) {
                        case "replace" -> toSet = targetState;
                        case "keep" -> {
                            if (prev.isAir()) toSet = targetState;
                        }
                        case "outline" -> {
                            if (onShell) toSet = targetState;
                        }
                        case "hollow" -> toSet = onShell ? targetState : airState;
                        case "replace_filter" -> {
                            if (prev.getBlock() == filterBlock) toSet = targetState;
                        }
                        default -> {
                            return ToolCallResult.error("Unsupported fill mode: " + mode);
                        }
                    }

                    if (toSet != null) {
                        placements.add(new Placement(pos, toSet));
                    }
                }
            }
        }

        JsonObject out = new JsonObject();
        out.addProperty("mode", mode);
        out.addProperty("dimension", level.dimension().identifier().toString());
        out.addProperty("block", BlockStateParser.serialize(targetState));
        placeBlocks(level, placements, Block.UPDATE_CLIENTS, out);
        out.addProperty("regionVolume", volume);
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolBuildStructure(JsonObject args) {
        ServerLevel level = resolveLevel(optString(args, "dimension"));
        if (!args.has("blocks") || !args.get("blocks").isJsonArray()) {
            return ToolCallResult.error("'blocks' array is required.");
        }
        JsonArray arr = args.getAsJsonArray("blocks");
        if (arr.size() > config.maxBuildBlocks) {
            return ToolCallResult.error("Block count " + arr.size() + " exceeds maxBuildBlocks (" + config.maxBuildBlocks + ").");
        }
        int ox = optInt(args, "originX", 0);
        int oy = optInt(args, "originY", 0);
        int oz = optInt(args, "originZ", 0);

        Map<String, BlockState> stateCache = new LinkedHashMap<>();
        List<Placement> placements = new ArrayList<>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            try {
                JsonObject obj = arr.get(i).getAsJsonObject();
                BlockPos pos = new BlockPos(Math.addExact(ox, reqInt(obj, "x")), Math.addExact(oy, reqInt(obj, "y")),
                        Math.addExact(oz, reqInt(obj, "z")));
                requireInWorld(level, pos);
                placements.add(new Placement(pos, stateCache.computeIfAbsent(reqString(obj, "block"), s -> parseBlockState(level, s))));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Nothing was placed. blocks[" + i + "] is invalid: " + e.getMessage(), e);
            }
        }
        requireLoadable(level, placements.stream().map(p -> ChunkPos.containing(p.pos())));

        JsonObject out = new JsonObject();
        out.addProperty("placedBlocks", placements.size());
        placeBlocks(level, placements, Block.UPDATE_ALL, out);
        out.addProperty("dimension", level.dimension().identifier().toString());
        out.addProperty("undoStackDepth", undoStack().size());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    /** Places blocks as one undo step and reports the outcome in out. */
    private void placeBlocks(ServerLevel level, List<Placement> placements, int flags, JsonObject out) {
        // Taken before anything is placed, because removing one half of a door or bed also removes the other.
        Map<BlockPos, Original> originals = new LinkedHashMap<>();
        for (Placement p : placements) {
            originals.computeIfAbsent(p.pos(), pos -> {
                BlockState state = level.getBlockState(pos);
                BlockEntity entity = state.hasBlockEntity() ? level.getBlockEntity(pos) : null;
                return new Original(state, entity, entity == null ? null : entity.saveWithFullMetadata(level.registryAccess()));
            });
        }
        List<BlockSnapshot> undo = new ArrayList<>();
        int emptiedContainers = 0;
        try {
            for (Placement p : placements) {
                // Without this flag a chest spills its items, and undo would then duplicate them.
                level.setBlock(p.pos(), p.state(), flags | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS);
            }
        } finally {
            for (Map.Entry<BlockPos, Original> e : originals.entrySet()) {
                BlockPos pos = e.getKey();
                Original original = e.getValue();
                boolean entityKept = original.entity() == null || level.getBlockEntity(pos) == original.entity();
                if (entityKept && level.getBlockState(pos).equals(original.state())) continue;
                CompoundTag contents = entityKept ? null : original.contents();
                undo.add(new BlockSnapshot(level.dimension(), pos, original.state(), contents));
                if (contents != null && (contents.contains("LootTable") || !contents.getListOrEmpty("Items").isEmpty())) {
                    emptiedContainers++;
                }
            }
            if (!undo.isEmpty()) {
                Deque<List<BlockSnapshot>> stack = undoStack();
                stack.addFirst(undo);
                if (stack.size() > MAX_UNDO_HISTORY) {
                    stack.removeLast();
                }
            }
        }
        out.addProperty("changedBlocks", undo.size());
        if (emptiedContainers > 0) {
            out.addProperty("warning", emptiedContainers + " container(s) with items were replaced. Only undo_last_build brings the items back.");
        }
    }

    private Deque<List<BlockSnapshot>> undoStack() {
        String caller = caller();
        return undoStacks.computeIfAbsent(caller == null ? "" : caller.toLowerCase(Locale.ROOT), k -> new ArrayDeque<>());
    }

    private ToolCallResult toolUndoLastBuild() {
        List<BlockSnapshot> last = undoStack().pollFirst();
        if (last == null) {
            return ToolCallResult.error("Undo stack is empty.");
        }
        // Known shape: restoring one half of a door or bed must not break the half that is not back yet.
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        int restored = 0;
        // Restore in reverse order so overlapping edits unwind accurately
        for (int i = last.size() - 1; i >= 0; i--) {
            BlockSnapshot snap = last.get(i);
            ServerLevel lvl = server.getLevel(snap.dimension());
            if (lvl != null) {
                if (snap.blockEntity() != null && lvl.getBlockState(snap.pos()).hasBlockEntity()) {
                    // Drops what players stored here since the build instead of overwriting it.
                    lvl.setBlock(snap.pos(), Blocks.AIR.defaultBlockState(), flags);
                }
                lvl.setBlock(snap.pos(), snap.previousState(), flags);
                if (snap.blockEntity() != null) {
                    BlockEntity contents = BlockEntity.loadStatic(snap.pos(), snap.previousState(), snap.blockEntity(), lvl.registryAccess());
                    if (contents != null) {
                        lvl.setBlockEntity(contents);
                    }
                }
                restored++;
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("restoredBlocks", restored);
        out.addProperty("remainingUndoDepth", undoStack().size());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolRunCommand(JsonObject args) {
        if (!config.allowRunCommand) {
            return ToolCallResult.error("run_command is disabled in config/agy-terminal.json.");
        }
        String raw = reqString(args, "command").trim();
        if (raw.startsWith("/")) {
            raw = raw.substring(1);
        }
        if (raw.isEmpty()) {
            return ToolCallResult.error("Command cannot be empty.");
        }

        List<String> outputLines = new ArrayList<>();
        CommandSource capture = new CommandSource() {
            @Override
            public void sendSystemMessage(Component component) {
                outputLines.add(component.getString());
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
        String asPlayer = optString(args, "asPlayer");
        if (asPlayer != null && !asPlayer.isBlank()) {
            ServerPlayer p = resolvePlayer(asPlayer);
            if (p == null) {
                return ToolCallResult.error("Player is not online, so nothing was run: " + asPlayer);
            }
            base = p.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS);
        }
        AtomicBoolean succeeded = new AtomicBoolean(); // stays false for unknown commands and when no target matched
        CommandSourceStack source = base.withSource(capture).withCallback((success, result) -> {
            if (success) succeeded.set(true);
        });
        server.getCommands().performPrefixedCommand(source, "/" + raw);

        JsonObject out = new JsonObject();
        out.addProperty("success", succeeded.get());
        out.addProperty("command", "/" + raw);
        JsonArray lines = new JsonArray();
        for (String line : outputLines) {
            lines.add(line);
        }
        out.add("output", lines);
        return new ToolCallResult(GSON.toJson(out), !succeeded.get());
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
        return ToolCallResult.ok(GSON.toJson(out));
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
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolTeleportPlayer(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) {
            return ToolCallResult.error("No matching online player found.");
        }
        double x = reqDouble(args, "x");
        double y = reqDouble(args, "y");
        double z = reqDouble(args, "z");
        String dim = optString(args, "dimension");
        ServerLevel targetLevel = (dim != null && !dim.isBlank()) ? resolveLevel(dim) : player.level();
        float yaw = (float) optDouble(args, "yaw", player.getYRot());
        float pitch = (float) optDouble(args, "pitch", player.getXRot());

        player.teleportTo(targetLevel, x, y, z, Set.of(), yaw, pitch, true);

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("dimension", targetLevel.dimension().identifier().toString());
        out.addProperty("x", x);
        out.addProperty("y", y);
        out.addProperty("z", z);
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolGiveItem(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) {
            return ToolCallResult.error("No matching online player found.");
        }
        String item = reqString(args, "item").trim();
        int count = Math.max(1, optInt(args, "count", 1));
        JsonObject cmdArgs = new JsonObject();
        cmdArgs.addProperty("command", "give " + player.getName().getString() + " " + item + " " + count);
        return toolRunCommand(cmdArgs);
    }

    // ======================== Player Character Control Implementations ========================

    private record WalkDispatch(boolean ok, String error, String playerName, double tx, double ty, double tz,
                                int waypoints, boolean pathReachedGoal, boolean usesPathfinder) {}

    private record PosSnap(boolean online, double x, double y, double z, int foodLevel) {}

    private WalkDispatch dispatchAStarWalk(String playerName, double x, Double optY, double z,
                                           boolean sprint, boolean sneak, int durationTicks, double tolerance) {
        return runOnServer(() -> {
            ServerPlayer player = resolvePlayer(playerName);
            if (player == null) {
                return new WalkDispatch(false, "No matching online player found.", null, x, 0, z, 0, false, false);
            }
            double targetY = optY != null ? optY : player.getY();
            BlockPos startPos = player.blockPosition();
            BlockPos goalPos = BlockPos.containing(x, targetY, z);

            boolean supportsPath = ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerPathPayload.TYPE);
            boolean supportsLegacy = ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerControlPayload.TYPE);
            if (!supportsPath && !supportsLegacy) {
                return new WalkDispatch(false,
                        "Player client needs agy-terminal v1.0.11+ for A* pathfinding walk_to.",
                        player.getName().getString(), x, targetY, z, 0, false, false);
            }

            if (supportsPath) {
                ServerPathfinder.PathResult pr = ServerPathfinder.findPath(player.level(), startPos, goalPos, Math.max(1.2, tolerance));
                List<BlockPos> pts = pr.waypoints();
                if (pts.isEmpty()) {
                    pts = List.of(goalPos);
                }
                ServerPlayNetworking.send(player, new TerminalPayloads.PlayerPathPayload(
                        pts, sprint, sneak, durationTicks, tolerance
                ));
                return new WalkDispatch(true, null, player.getName().getString(), x, targetY, z,
                        pts.size(), pr.reachedGoal(), true);
            } else {
                ServerPlayNetworking.send(player, new TerminalPayloads.PlayerControlPayload(
                        "walk_to", x, targetY, z, 0f, 0f,
                        true, false, false, false, false, sneak, sprint,
                        durationTicks, tolerance
                ));
                return new WalkDispatch(true, null, player.getName().getString(), x, targetY, z,
                        1, true, false);
            }
        });
    }

    private PosSnap readPlayerPos(String playerName) {
        return runOnServer(() -> {
            ServerPlayer p = resolvePlayer(playerName);
            if (p == null) return new PosSnap(false, 0, 0, 0, 0);
            return new PosSnap(true, p.getX(), p.getY(), p.getZ(), p.getFoodData().getFoodLevel());
        });
    }

    private void sendStopControl(String playerName) {
        runOnServer(() -> {
            ServerPlayer p = resolvePlayer(playerName);
            if (p != null && ServerPlayNetworking.canSend(p, TerminalPayloads.PlayerControlPayload.TYPE)) {
                ServerPlayNetworking.send(p, new TerminalPayloads.PlayerControlPayload(
                        "stop", 0, 0, 0, 0f, 0f,
                        false, false, false, false, false, false, false, 0, 0
                ));
            }
            return null;
        });
    }

    private ToolCallResult toolWalkToBlocking(JsonObject args) {
        String playerName = optString(args, "player");
        double x = reqDouble(args, "x");
        Double optY = args.has("y") && !args.get("y").isJsonNull() ? args.get("y").getAsDouble() : null;
        double z = reqDouble(args, "z");
        boolean sprint = optBool(args, "sprint", true);
        boolean sneak = optBool(args, "sneak", false);
        double maxSeconds = Math.max(1.0, Math.min(MAX_WALK_SECONDS, optDouble(args, "maxSeconds", 20.0)));
        double tolerance = Math.max(0.6, optDouble(args, "tolerance", 1.5));
        boolean waitForArrival = optBool(args, "waitForArrival", true);
        int durationTicks = (int) Math.round(maxSeconds * 20.0);

        WalkDispatch dispatch = dispatchAStarWalk(playerName, x, optY, z, sprint, sneak, durationTicks, tolerance);
        if (!dispatch.ok()) {
            return ToolCallResult.error(dispatch.error());
        }

        if (!waitForArrival) {
            JsonObject out = new JsonObject();
            out.addProperty("status", "walking_started");
            out.addProperty("player", dispatch.playerName());
            out.addProperty("waypoints", dispatch.waypoints());
            out.addProperty("pathfinder", dispatch.usesPathfinder());
            out.addProperty("targetX", dispatch.tx());
            out.addProperty("targetY", dispatch.ty());
            out.addProperty("targetZ", dispatch.tz());
            return ToolCallResult.ok(GSON.toJson(out));
        }

        long startMs = System.currentTimeMillis();
        long deadlineMs = startMs + (long) (maxSeconds * 1000.0);
        PosSnap lastSnap = readPlayerPos(dispatch.playerName());
        double anchorX = lastSnap.x(), anchorZ = lastSnap.z();
        long lastProgressMs = startMs;
        boolean repathedOnce = false;
        boolean arrived = false;
        String reason = "timeout";

        while (System.currentTimeMillis() < deadlineMs) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                reason = "interrupted";
                break;
            }

            PosSnap cur = readPlayerPos(dispatch.playerName());
            if (!cur.online()) {
                reason = "player_disconnected";
                break;
            }
            lastSnap = cur;

            double horiz = Math.hypot(dispatch.tx() - cur.x(), dispatch.tz() - cur.z());
            double dy = Math.abs(dispatch.ty() - cur.y());
            if (horiz <= tolerance + 0.35 && dy <= Math.max(2.5, tolerance + 1.5)) {
                arrived = true;
                reason = "arrived";
                break;
            }

            double moved = Math.hypot(cur.x() - anchorX, cur.z() - anchorZ);
            if (moved >= 0.45) {
                anchorX = cur.x();
                anchorZ = cur.z();
                lastProgressMs = System.currentTimeMillis();
            } else if (System.currentTimeMillis() - lastProgressMs >= 2400) {
                if (!repathedOnce && dispatch.usesPathfinder()) {
                    repathedOnce = true;
                    lastProgressMs = System.currentTimeMillis();
                    int remTicks = Math.max(20, (int) ((deadlineMs - System.currentTimeMillis()) / 50));
                    dispatchAStarWalk(dispatch.playerName(), dispatch.tx(), dispatch.ty(), dispatch.tz(),
                            sprint, sneak, remTicks, tolerance);
                } else {
                    reason = "blocked_or_stuck";
                    break;
                }
            }
        }

        sendStopControl(dispatch.playerName());
        double finalDist = Math.hypot(dispatch.tx() - lastSnap.x(), dispatch.tz() - lastSnap.z());
        double elapsed = Math.round((System.currentTimeMillis() - startMs) / 100.0) / 10.0;

        JsonObject out = new JsonObject();
        out.addProperty("arrived", arrived);
        out.addProperty("reason", reason);
        out.addProperty("player", dispatch.playerName());
        out.addProperty("x", Math.round(lastSnap.x() * 100.0) / 100.0);
        out.addProperty("y", Math.round(lastSnap.y() * 100.0) / 100.0);
        out.addProperty("z", Math.round(lastSnap.z() * 100.0) / 100.0);
        out.addProperty("remainingDistance", Math.round(finalDist * 100.0) / 100.0);
        out.addProperty("waypointsComputed", dispatch.waypoints());
        out.addProperty("elapsedSeconds", elapsed);
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolMovePlayerBlocking(JsonObject args) {
        int durationTicks = Math.max(1, Math.min(600, optInt(args, "durationTicks", 20)));
        boolean wait = optBool(args, "waitForCompletion", durationTicks <= 200);

        ToolCallResult startRes = runOnServer(() -> toolMovePlayer(args));
        if (startRes.isError() || !wait) {
            return startRes;
        }
        try {
            Thread.sleep(durationTicks * 50L + 100L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String playerName = optString(args, "player");
        PosSnap pos = readPlayerPos(playerName);
        JsonObject out = new JsonObject();
        out.addProperty("status", "completed");
        out.addProperty("durationTicks", durationTicks);
        if (pos.online()) {
            out.addProperty("x", Math.round(pos.x() * 100.0) / 100.0);
            out.addProperty("y", Math.round(pos.y() * 100.0) / 100.0);
            out.addProperty("z", Math.round(pos.z() * 100.0) / 100.0);
        }
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolMineBlockSmart(JsonObject args) {
        boolean autoWalk = optBool(args, "autoWalk", true);
        if (autoWalk && args.has("x") && args.has("y") && args.has("z")) {
            int bx = reqInt(args, "x"), by = reqInt(args, "y"), bz = reqInt(args, "z");
            String playerName = optString(args, "player");
            PosSnap pos = readPlayerPos(playerName);
            if (pos.online()) {
                double dist = Math.sqrt(Math.pow(bx + 0.5 - pos.x(), 2)
                        + Math.pow(by + 0.5 - (pos.y() + 1.0), 2)
                        + Math.pow(bz + 0.5 - pos.z(), 2));
                if (dist > 5.0 && dist <= 48.0) {
                    JsonObject walkArgs = new JsonObject();
                    if (playerName != null) walkArgs.addProperty("player", playerName);
                    walkArgs.addProperty("x", bx + 0.5);
                    walkArgs.addProperty("y", by);
                    walkArgs.addProperty("z", bz + 0.5);
                    walkArgs.addProperty("tolerance", 2.8);
                    walkArgs.addProperty("maxSeconds", 15.0);
                    toolWalkToBlocking(walkArgs);
                }
            }
        }
        return runOnServer(() -> toolMineBlock(args));
    }

    private ToolCallResult toolAttackEntitySmart(JsonObject args) {
        boolean autoWalk = optBool(args, "autoWalk", true);
        if (autoWalk) {
            approachTargetEntityIfNeeded(args, 3.8);
        }
        return runOnServer(() -> toolAttackEntity(args));
    }

    private ToolCallResult toolInteractEntitySmart(JsonObject args) {
        boolean autoWalk = optBool(args, "autoWalk", true);
        if (autoWalk) {
            approachTargetEntityIfNeeded(args, 3.8);
        }
        return runOnServer(() -> toolInteractEntity(args));
    }

    private void approachTargetEntityIfNeeded(JsonObject args, double desiredRange) {
        String playerName = optString(args, "player");
        String targetUuid = optString(args, "uuid");
        String rawType = optString(args, "entityType");
        double maxRange = Math.max(4.0, Math.min(24.0, optDouble(args, "maxRange", 12.0)));

        double[] targetPos = runOnServer(() -> {
            ServerPlayer player = resolvePlayer(playerName);
            if (player == null) return null;
            String filterType = (rawType != null && !rawType.isBlank() && !rawType.contains(":"))
                    ? "minecraft:" + rawType.trim() : rawType;
            AABB box = player.getBoundingBox().inflate(maxRange);
            List<Entity> candidates = player.level().getEntities(player, box, e -> {
                if (!e.isAlive() || e == player) return false;
                if (targetUuid != null && !targetUuid.isBlank()) {
                    return e.getStringUUID().equalsIgnoreCase(targetUuid.trim());
                }
                if (filterType != null && !filterType.isBlank()) {
                    return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().equalsIgnoreCase(filterType);
                }
                return e instanceof LivingEntity;
            });
            if (candidates.isEmpty()) return null;
            candidates.sort(Comparator.comparingDouble(e -> e.distanceToSqr(player)));
            Entity t = candidates.getFirst();
            double d = Math.sqrt(t.distanceToSqr(player));
            if (d <= desiredRange) return null;
            return new double[]{t.getX(), t.getY(), t.getZ()};
        });

        if (targetPos != null) {
            JsonObject walkArgs = new JsonObject();
            if (playerName != null) walkArgs.addProperty("player", playerName);
            walkArgs.addProperty("x", targetPos[0]);
            walkArgs.addProperty("y", targetPos[1]);
            walkArgs.addProperty("z", targetPos[2]);
            walkArgs.addProperty("tolerance", 2.5);
            walkArgs.addProperty("maxSeconds", 8.0);
            toolWalkToBlocking(walkArgs);
        }
    }

    private ToolCallResult toolEatFoodBlocking(JsonObject args) {
        String playerName = optString(args, "player");
        PosSnap before = readPlayerPos(playerName);
        ToolCallResult res = runOnServer(() -> toolEatFood(args));
        if (res.isError()) return res;

        long endMs = System.currentTimeMillis() + 2100L;
        PosSnap after = before;
        while (System.currentTimeMillis() < endMs) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            after = readPlayerPos(playerName);
            if (!after.online() || after.foodLevel() > before.foodLevel()) {
                break;
            }
        }
        JsonObject out = com.google.gson.JsonParser.parseString(res.text()).getAsJsonObject();
        out.addProperty("status", after.foodLevel() > before.foodLevel() ? "ate_successfully" : "finished");
        out.addProperty("foodLevelBefore", before.foodLevel());
        out.addProperty("foodLevelAfter", after.foodLevel());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolMovePlayer(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");
        if (!ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerControlPayload.TYPE)) {
            return ToolCallResult.error("Player client needs agy-terminal v1.0.5+ for movement control.");
        }
        boolean forward = optBool(args, "forward", false);
        boolean backward = optBool(args, "backward", false);
        boolean left = optBool(args, "left", false);
        boolean right = optBool(args, "right", false);
        boolean jump = optBool(args, "jump", false);
        boolean sneak = optBool(args, "sneak", false);
        boolean sprint = optBool(args, "sprint", false);
        int durationTicks = Math.max(1, Math.min(600, optInt(args, "durationTicks", 20)));

        ServerPlayNetworking.send(player, new TerminalPayloads.PlayerControlPayload(
                "move", 0, 0, 0, 0f, 0f,
                forward, backward, left, right, jump, sneak, sprint,
                durationTicks, 0
        ));

        JsonObject out = new JsonObject();
        out.addProperty("status", "moving");
        out.addProperty("player", player.getName().getString());
        out.addProperty("durationTicks", durationTicks);
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolStopPlayerControl(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");
        if (ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerControlPayload.TYPE)) {
            ServerPlayNetworking.send(player, new TerminalPayloads.PlayerControlPayload(
                    "stop", 0, 0, 0, 0f, 0f,
                    false, false, false, false, false, false, false, 0, 0
            ));
        }
        JsonObject out = new JsonObject();
        out.addProperty("status", "stopped");
        out.addProperty("player", player.getName().getString());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolLookAt(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");

        float yaw;
        float pitch;
        if (args.has("x") && args.has("y") && args.has("z")) {
            Vec3 target = new Vec3(reqDouble(args, "x"), reqDouble(args, "y"), reqDouble(args, "z"));
            player.lookAt(EntityAnchorArgument.Anchor.EYES, target);
            yaw = player.getYRot();
            pitch = player.getXRot();
        } else if (args.has("yaw") || args.has("pitch")) {
            yaw = (float) optDouble(args, "yaw", player.getYRot());
            pitch = (float) Math.max(-90.0, Math.min(90.0, optDouble(args, "pitch", player.getXRot())));
            player.teleportTo(player.level(), player.getX(), player.getY(), player.getZ(), Set.of(), yaw, pitch, false);
        } else {
            return ToolCallResult.error("Provide either (x, y, z) or (yaw, pitch).");
        }

        if (ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerControlPayload.TYPE)) {
            ServerPlayNetworking.send(player, new TerminalPayloads.PlayerControlPayload(
                    "look", 0, 0, 0, yaw, pitch,
                    false, false, false, false, false, false, false, 0, 0
            ));
        }

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("yaw", Math.round(yaw * 10.0) / 10.0);
        out.addProperty("pitch", Math.round(pitch * 10.0) / 10.0);
        out.addProperty("facing", player.getDirection().getName());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolSelectHotbarSlot(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");
        Inventory inv = player.getInventory();

        int targetSlot = -1;
        String itemFilter = optString(args, "item");
        if (itemFilter != null && !itemFilter.isBlank()) {
            String wanted = itemFilter.trim().toLowerCase();
            if (!wanted.contains(":")) wanted = "minecraft:" + wanted;
            // First check hotbar 0..8
            for (int i = 0; i < 9; i++) {
                ItemStack s = inv.getItem(i);
                if (!s.isEmpty() && BuiltInRegistries.ITEM.getKey(s.getItem()).toString().equalsIgnoreCase(wanted)) {
                    targetSlot = i;
                    break;
                }
            }
            // If found in main inventory 9..35, swap into current hotbar slot
            if (targetSlot < 0) {
                for (int i = 9; i < 36; i++) {
                    ItemStack s = inv.getItem(i);
                    if (!s.isEmpty() && BuiltInRegistries.ITEM.getKey(s.getItem()).toString().equalsIgnoreCase(wanted)) {
                        int cur = inv.getSelectedSlot();
                        ItemStack old = inv.getItem(cur);
                        inv.setItem(cur, s);
                        inv.setItem(i, old);
                        targetSlot = cur;
                        break;
                    }
                }
            }
            if (targetSlot < 0) {
                return ToolCallResult.error("Item not found in player inventory: " + wanted);
            }
        } else if (args.has("slot")) {
            targetSlot = reqInt(args, "slot");
            if (targetSlot < 0 || targetSlot > 8) {
                return ToolCallResult.error("Slot must be between 0 and 8.");
            }
        } else {
            return ToolCallResult.error("Provide either 'slot' (0..8) or 'item' ID.");
        }

        inv.setSelectedSlot(targetSlot);
        player.connection.send(new ClientboundSetHeldSlotPacket(targetSlot));
        player.inventoryMenu.broadcastChanges();

        ItemStack held = inv.getSelectedItem();
        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("slot", targetSlot);
        out.addProperty("heldItem", held.isEmpty() ? "empty" : BuiltInRegistries.ITEM.getKey(held.getItem()) + " x" + held.getCount());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolMineBlock(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");

        BlockPos pos;
        if (args.has("x") && args.has("y") && args.has("z")) {
            pos = new BlockPos(reqInt(args, "x"), reqInt(args, "y"), reqInt(args, "z"));
        } else {
            Vec3 eye = player.getEyePosition();
            Vec3 look = player.getLookAngle();
            BlockHitResult hit = player.level().clip(new ClipContext(
                    eye, eye.add(look.scale(8.0)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
            if (hit.getType() != HitResult.Type.BLOCK) {
                return ToolCallResult.error("Player is not looking at any block within 8 blocks.");
            }
            pos = hit.getBlockPos();
        }

        BlockState prev = player.level().getBlockState(pos);
        if (prev.isAir()) {
            return ToolCallResult.error("Target position is already air.");
        }
        player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(pos));
        player.swing(InteractionHand.MAIN_HAND);
        boolean destroyed = player.gameMode.destroyBlock(pos);

        JsonObject out = new JsonObject();
        out.addProperty("destroyed", destroyed);
        out.addProperty("block", BlockStateParser.serialize(prev));
        out.addProperty("x", pos.getX());
        out.addProperty("y", pos.getY());
        out.addProperty("z", pos.getZ());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolUseItem(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");

        InteractionHand hand = optBool(args, "offhand", false) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        ItemStack stack = player.getItemInHand(hand);
        InteractionResult res;

        if (args.has("x") && args.has("y") && args.has("z")) {
            BlockPos pos = new BlockPos(reqInt(args, "x"), reqInt(args, "y"), reqInt(args, "z"));
            String faceStr = optString(args, "face");
            Direction dir = Direction.UP;
            if (faceStr != null && !faceStr.isBlank()) {
                Direction parsed = Direction.byName(faceStr.trim().toLowerCase());
                if (parsed != null) dir = parsed;
            }
            Vec3 hitLoc = Vec3.atCenterOf(pos).add(dir.getStepX() * 0.5, dir.getStepY() * 0.5, dir.getStepZ() * 0.5);
            player.lookAt(EntityAnchorArgument.Anchor.EYES, hitLoc);
            BlockHitResult hit = new BlockHitResult(hitLoc, dir, pos, false);
            res = player.gameMode.useItemOn(player, player.level(), stack, hand, hit);
        } else {
            res = player.gameMode.useItem(player, player.level(), stack, hand);
        }
        player.swing(hand);

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("hand", hand.name());
        out.addProperty("result", res.toString());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolAttackEntity(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");

        double maxRange = Math.max(1.0, Math.min(16.0, optDouble(args, "maxRange", 6.0)));
        String targetUuid = optString(args, "uuid");
        String entityType = optString(args, "entityType");
        if (entityType != null && !entityType.isBlank() && !entityType.contains(":")) {
            entityType = "minecraft:" + entityType.trim();
        }
        final String filterType = entityType;

        AABB box = player.getBoundingBox().inflate(maxRange);
        List<Entity> candidates = player.level().getEntities(player, box, e -> {
            if (!e.isAlive() || e == player) return false;
            if (targetUuid != null && !targetUuid.isBlank()) {
                return e.getStringUUID().equalsIgnoreCase(targetUuid.trim());
            }
            if (filterType != null && !filterType.isBlank()) {
                return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().equalsIgnoreCase(filterType);
            }
            return e instanceof LivingEntity;
        });

        if (candidates.isEmpty()) {
            return ToolCallResult.error("No matching entity found within " + maxRange + " blocks.");
        }
        candidates.sort(Comparator.comparingDouble(e -> e.distanceToSqr(player)));
        Entity target = candidates.getFirst();

        player.lookAt(EntityAnchorArgument.Anchor.EYES, target.getEyePosition());
        player.swing(InteractionHand.MAIN_HAND);
        player.attack(target);

        JsonObject out = new JsonObject();
        out.addProperty("attacked", target.getName().getString());
        out.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()).toString());
        out.addProperty("uuid", target.getStringUUID());
        if (target instanceof LivingEntity living) {
            out.addProperty("remainingHealth", living.getHealth());
        }
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolDropItem(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");
        boolean dropAll = optBool(args, "dropAll", false);
        ItemStack before = player.getMainHandItem().copy();
        if (before.isEmpty()) {
            return ToolCallResult.error("Player is not holding any item.");
        }
        player.drop(dropAll);
        player.swing(InteractionHand.MAIN_HAND);

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("droppedItem", BuiltInRegistries.ITEM.getKey(before.getItem()).toString());
        out.addProperty("dropAll", dropAll);
        return ToolCallResult.ok(GSON.toJson(out));
    }

    // ======================== Carpet ActionPack & Mineflayer-Inspired Implementations ========================

    private ToolCallResult toolPlayerAction(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");
        if (!ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerActionPayload.TYPE)) {
            return ToolCallResult.error("Player client needs agy-terminal v1.0.6+ for player_action.");
        }
        String action = reqString(args, "action").trim().toLowerCase();
        String trigger = reqString(args, "trigger").trim().toLowerCase();
        if (!Set.of("attack", "use", "jump", "sneak", "sprint", "all").contains(action)) {
            return ToolCallResult.error("Unsupported action: " + action + " (use attack, use, jump, sneak, sprint, or all)");
        }
        if (!Set.of("once", "continuous", "interval", "stop").contains(trigger)) {
            return ToolCallResult.error("Unsupported trigger: " + trigger + " (use once, continuous, interval, or stop)");
        }
        int intervalTicks = Math.max(1, Math.min(20 * 60, optInt(args, "intervalTicks", 12)));
        int durationTicks = Math.max(0, Math.min(20 * 600, optInt(args, "durationTicks", 0)));

        ServerPlayNetworking.send(player, new TerminalPayloads.PlayerActionPayload(
                action, trigger, intervalTicks, durationTicks, -1, 0.0, false
        ));

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("action", action);
        out.addProperty("trigger", trigger);
        if ("interval".equals(trigger)) out.addProperty("intervalTicks", intervalTicks);
        if (durationTicks > 0) out.addProperty("durationTicks", durationTicks);
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolFollowEntity(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");
        if (!ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerActionPayload.TYPE)) {
            return ToolCallResult.error("Player client needs agy-terminal v1.0.6+ for follow_entity.");
        }

        Entity target = null;
        String targetPlayerName = optString(args, "targetPlayer");
        String targetUuid = optString(args, "uuid");
        String entityType = optString(args, "entityType");

        if (targetPlayerName != null && !targetPlayerName.isBlank()) {
            target = server.getPlayerList().getPlayerByName(targetPlayerName.trim());
            if (target == null || target == player || target.level() != player.level()) {
                return ToolCallResult.error("Target player not found in the same dimension: " + targetPlayerName);
            }
        } else {
            if (entityType != null && !entityType.isBlank() && !entityType.contains(":")) {
                entityType = "minecraft:" + entityType.trim();
            }
            final String filterType = entityType;
            AABB box = player.getBoundingBox().inflate(64.0);
            List<Entity> found = player.level().getEntities(player, box, e -> {
                if (!e.isAlive() || e == player) return false;
                if (targetUuid != null && !targetUuid.isBlank()) {
                    return e.getStringUUID().equalsIgnoreCase(targetUuid.trim());
                }
                if (filterType != null && !filterType.isBlank()) {
                    return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().equalsIgnoreCase(filterType);
                }
                return e instanceof LivingEntity;
            });
            if (found.isEmpty()) {
                return ToolCallResult.error("No matching entity found within 64 blocks to follow.");
            }
            found.sort(Comparator.comparingDouble(e -> e.distanceToSqr(player)));
            target = found.getFirst();
        }

        double distance = Math.max(1.2, Math.min(20.0, optDouble(args, "distance", 2.5)));
        boolean sprint = optBool(args, "sprint", true);
        int durationTicks = (int) Math.round(Math.max(1.0, Math.min(600.0, optDouble(args, "durationSeconds", 60.0))) * 20.0);

        ServerPlayNetworking.send(player, new TerminalPayloads.PlayerActionPayload(
                "follow", "continuous", 1, durationTicks, target.getId(), distance, sprint
        ));

        JsonObject out = new JsonObject();
        out.addProperty("status", "following");
        out.addProperty("player", player.getName().getString());
        out.addProperty("targetName", target.getName().getString());
        out.addProperty("targetType", BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()).toString());
        out.addProperty("targetUuid", target.getStringUUID());
        out.addProperty("followDistance", distance);
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolFindBlocks(JsonObject args) {
        String query = reqString(args, "block").trim().toLowerCase();
        ServerLevel level;
        int cx, cy, cz;

        if (args.has("x") && args.has("y") && args.has("z")) {
            level = resolveLevel(optString(args, "dimension"));
            cx = reqInt(args, "x");
            cy = reqInt(args, "y");
            cz = reqInt(args, "z");
            requireInWorld(level, new BlockPos(cx, cy, cz));
        } else {
            ServerPlayer p = resolvePlayer(optString(args, "player"));
            if (p == null) return ToolCallResult.error("Provide x/y/z or have a player online.");
            level = p.level();
            cx = p.getBlockX();
            cy = p.getBlockY();
            cz = p.getBlockZ();
        }

        int radius = Math.max(1, Math.min(32, optInt(args, "radius", 16)));
        int maxResults = Math.max(1, Math.min(100, optInt(args, "maxResults", 20)));
        boolean exactMatch = query.contains(":");

        record FoundBlock(int x, int y, int z, double distSq, String blockId) {}
        List<FoundBlock> matches = new ArrayList<>();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        int minY = Math.max(level.getMinY(), cy - radius);
        int maxY = Math.min(level.getMaxY(), cy + radius);
        requireLoadable(level, chunksBetween(cx - radius, cz - radius, cx + radius, cz + radius));

        for (int y = minY; y <= maxY; y++) {
            for (int z = cz - radius; z <= cz + radius; z++) {
                for (int x = cx - radius; x <= cx + radius; x++) {
                    cursor.set(x, y, z);
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir() && !query.equals("air") && !query.equals("minecraft:air")) continue;
                    String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().toLowerCase();
                    boolean hit = exactMatch ? id.equals(query) : id.contains(query);
                    if (hit) {
                        double dx = x - cx, dy = y - cy, dz = z - cz;
                        matches.add(new FoundBlock(x, y, z, dx * dx + dy * dy + dz * dz, id));
                    }
                }
            }
        }

        matches.sort(Comparator.comparingDouble(FoundBlock::distSq));
        JsonArray arr = new JsonArray();
        int limit = Math.min(maxResults, matches.size());
        for (int i = 0; i < limit; i++) {
            FoundBlock fb = matches.get(i);
            JsonObject o = new JsonObject();
            o.addProperty("x", fb.x());
            o.addProperty("y", fb.y());
            o.addProperty("z", fb.z());
            o.addProperty("distance", Math.round(Math.sqrt(fb.distSq()) * 100.0) / 100.0);
            o.addProperty("block", fb.blockId());
            arr.add(o);
        }

        JsonObject out = new JsonObject();
        out.addProperty("query", query);
        out.addProperty("dimension", level.dimension().identifier().toString());
        out.addProperty("radius", radius);
        out.addProperty("totalMatches", matches.size());
        out.add("blocks", arr);
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolEatFood(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");
        Inventory inv = player.getInventory();
        String preferred = optString(args, "item");
        if (preferred != null && !preferred.isBlank() && !preferred.contains(":")) {
            preferred = "minecraft:" + preferred.trim();
        }

        int bestSlot = -1;
        int bestNutrition = -1;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            FoodProperties food = s.get(DataComponents.FOOD);
            if (food == null) continue;
            String id = BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
            if (preferred != null && !preferred.isBlank()) {
                if (id.equalsIgnoreCase(preferred)) {
                    bestSlot = i;
                    bestNutrition = food.nutrition();
                    break;
                }
            } else if (food.nutrition() > bestNutrition) {
                bestNutrition = food.nutrition();
                bestSlot = i;
            }
        }

        if (bestSlot < 0) {
            return ToolCallResult.error("No edible food found in player inventory.");
        }

        int hotbarSlot;
        if (bestSlot < 9) {
            hotbarSlot = bestSlot;
        } else {
            hotbarSlot = inv.getSelectedSlot();
            ItemStack old = inv.getItem(hotbarSlot);
            ItemStack foodStack = inv.getItem(bestSlot);
            inv.setItem(hotbarSlot, foodStack);
            inv.setItem(bestSlot, old);
        }

        inv.setSelectedSlot(hotbarSlot);
        player.connection.send(new ClientboundSetHeldSlotPacket(hotbarSlot));
        player.inventoryMenu.broadcastChanges();

        ItemStack chosen = inv.getSelectedItem();
        if (ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerActionPayload.TYPE)) {
            // Hold right-click for 38 ticks (~1.9s) to finish eating cleanly
            ServerPlayNetworking.send(player, new TerminalPayloads.PlayerActionPayload(
                    "use", "continuous", 1, 38, -1, 0.0, false
            ));
        } else {
            player.gameMode.useItem(player, player.level(), chosen, InteractionHand.MAIN_HAND);
        }

        JsonObject out = new JsonObject();
        out.addProperty("status", "eating");
        out.addProperty("player", player.getName().getString());
        out.addProperty("food", BuiltInRegistries.ITEM.getKey(chosen.getItem()).toString());
        out.addProperty("nutrition", bestNutrition);
        out.addProperty("currentFoodLevel", player.getFoodData().getFoodLevel());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolSwapHands(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");

        ItemStack main = player.getMainHandItem().copy();
        ItemStack off = player.getOffhandItem().copy();
        player.setItemInHand(InteractionHand.MAIN_HAND, off);
        player.setItemInHand(InteractionHand.OFF_HAND, main);
        player.inventoryMenu.broadcastChanges();

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("mainHand", off.isEmpty() ? "empty" : BuiltInRegistries.ITEM.getKey(off.getItem()) + " x" + off.getCount());
        out.addProperty("offHand", main.isEmpty() ? "empty" : BuiltInRegistries.ITEM.getKey(main.getItem()) + " x" + main.getCount());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolInteractEntity(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");

        double maxRange = Math.max(1.0, Math.min(16.0, optDouble(args, "maxRange", 6.0)));
        String targetUuid = optString(args, "uuid");
        String entityType = optString(args, "entityType");
        if (entityType != null && !entityType.isBlank() && !entityType.contains(":")) {
            entityType = "minecraft:" + entityType.trim();
        }
        final String filterType = entityType;

        AABB box = player.getBoundingBox().inflate(maxRange);
        List<Entity> found = player.level().getEntities(player, box, e -> {
            if (!e.isAlive() || e == player) return false;
            if (targetUuid != null && !targetUuid.isBlank()) {
                return e.getStringUUID().equalsIgnoreCase(targetUuid.trim());
            }
            if (filterType != null && !filterType.isBlank()) {
                return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().equalsIgnoreCase(filterType);
            }
            return true;
        });

        if (found.isEmpty()) {
            return ToolCallResult.error("No matching entity found within " + maxRange + " blocks.");
        }
        found.sort(Comparator.comparingDouble(e -> e.distanceToSqr(player)));
        Entity target = found.getFirst();

        InteractionHand hand = optBool(args, "offhand", false) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        player.lookAt(EntityAnchorArgument.Anchor.EYES, target.getEyePosition());
        InteractionResult res = player.interactOn(target, hand, target.position());
        player.swing(hand);

        JsonObject out = new JsonObject();
        out.addProperty("interactedWith", target.getName().getString());
        out.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()).toString());
        out.addProperty("uuid", target.getStringUUID());
        out.addProperty("result", res.toString());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolMountEntity(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");

        double maxRange = Math.max(1.0, Math.min(16.0, optDouble(args, "maxRange", 6.0)));
        String targetUuid = optString(args, "uuid");
        String entityType = optString(args, "entityType");
        if (entityType != null && !entityType.isBlank() && !entityType.contains(":")) {
            entityType = "minecraft:" + entityType.trim();
        }
        final String filterType = entityType;

        AABB box = player.getBoundingBox().inflate(maxRange);
        List<Entity> found = player.level().getEntities(player, box, e -> {
            if (!e.isAlive() || e == player) return false;
            if (targetUuid != null && !targetUuid.isBlank()) {
                return e.getStringUUID().equalsIgnoreCase(targetUuid.trim());
            }
            if (filterType != null && !filterType.isBlank()) {
                return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().equalsIgnoreCase(filterType);
            }
            String id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
            return id.contains("boat") || id.contains("raft") || id.contains("minecart")
                    || id.contains("horse") || id.contains("donkey") || id.contains("mule")
                    || id.contains("camel") || id.contains("llama") || id.contains("strider") || id.contains("pig");
        });

        if (found.isEmpty()) {
            return ToolCallResult.error("No ridable entity found within " + maxRange + " blocks.");
        }
        found.sort(Comparator.comparingDouble(e -> e.distanceToSqr(player)));
        Entity vehicle = found.getFirst();
        boolean mounted = player.startRiding(vehicle);

        JsonObject out = new JsonObject();
        out.addProperty("mounted", mounted);
        out.addProperty("vehicle", vehicle.getName().getString());
        out.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(vehicle.getType()).toString());
        out.addProperty("uuid", vehicle.getStringUUID());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolDismount(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");
        boolean wasPassenger = player.isPassenger();
        player.stopRiding();

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("wasPassenger", wasPassenger);
        out.addProperty("isPassengerNow", player.isPassenger());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private ToolCallResult toolMoveInventoryItem(JsonObject args) {
        ServerPlayer player = resolvePlayer(optString(args, "player"));
        if (player == null) return ToolCallResult.error("No matching online player found.");

        String fromSpec = reqString(args, "fromSlot").trim().toLowerCase();
        String toSpec = reqString(args, "toSlot").trim().toLowerCase();

        ItemStack fromStack = getPlayerSlotItem(player, fromSpec).copy();
        ItemStack toStack = getPlayerSlotItem(player, toSpec).copy();
        setPlayerSlotItem(player, toSpec, fromStack);
        setPlayerSlotItem(player, fromSpec, toStack);
        player.inventoryMenu.broadcastChanges();

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("fromSlot", fromSpec);
        out.addProperty("toSlot", toSpec);
        out.addProperty("movedToDest", fromStack.isEmpty() ? "empty" : BuiltInRegistries.ITEM.getKey(fromStack.getItem()) + " x" + fromStack.getCount());
        out.addProperty("swappedToSource", toStack.isEmpty() ? "empty" : BuiltInRegistries.ITEM.getKey(toStack.getItem()) + " x" + toStack.getCount());
        return ToolCallResult.ok(GSON.toJson(out));
    }

    private static ItemStack getPlayerSlotItem(ServerPlayer player, String spec) {
        return switch (spec) {
            case "offhand" -> player.getItemBySlot(EquipmentSlot.OFFHAND);
            case "head", "helmet" -> player.getItemBySlot(EquipmentSlot.HEAD);
            case "chest", "chestplate" -> player.getItemBySlot(EquipmentSlot.CHEST);
            case "legs", "leggings" -> player.getItemBySlot(EquipmentSlot.LEGS);
            case "feet", "boots" -> player.getItemBySlot(EquipmentSlot.FEET);
            default -> {
                int idx = parseInvIndex(spec);
                yield player.getInventory().getItem(idx);
            }
        };
    }

    private static void setPlayerSlotItem(ServerPlayer player, String spec, ItemStack stack) {
        switch (spec) {
            case "offhand" -> player.setItemSlot(EquipmentSlot.OFFHAND, stack);
            case "head", "helmet" -> player.setItemSlot(EquipmentSlot.HEAD, stack);
            case "chest", "chestplate" -> player.setItemSlot(EquipmentSlot.CHEST, stack);
            case "legs", "leggings" -> player.setItemSlot(EquipmentSlot.LEGS, stack);
            case "feet", "boots" -> player.setItemSlot(EquipmentSlot.FEET, stack);
            default -> player.getInventory().setItem(parseInvIndex(spec), stack);
        }
    }

    private static int parseInvIndex(String spec) {
        try {
            int idx = Integer.parseInt(spec);
            if (idx < 0 || idx > 35) {
                throw new IllegalArgumentException("Inventory slot index must be 0..35, got: " + idx);
            }
            return idx;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid slot spec '" + spec + "' (use 0..35, offhand, head, chest, legs, feet)");
        }
    }

    /** The named player, or by default the one who owns the calling terminal. Null if they are not online. */
    private ServerPlayer resolvePlayer(String name) {
        if (name != null && !name.isBlank()) {
            return server.getPlayerList().getPlayerByName(name.trim());
        }
        ServerPlayer player = defaultPlayer();
        List<ServerPlayer> online = server.getPlayerList().getPlayers();
        if (player == null && caller() == null && online.size() > 1) {
            throw new IllegalArgumentException("Several players are online, so say which one with 'player': "
                    + online.stream().map(p -> p.getName().getString()).collect(Collectors.joining(", ")));
        }
        return player;
    }

    private ServerPlayer defaultPlayer() {
        String caller = caller();
        if (caller != null) {
            return server.getPlayerList().getPlayerByName(caller);
        }
        List<ServerPlayer> online = server.getPlayerList().getPlayers();
        return online.size() == 1 ? online.getFirst() : null;
    }

    private static long volume(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        // Through double, so that huge boxes saturate instead of overflowing past the limit check.
        return (long) (((double) maxX - minX + 1) * ((double) maxY - minY + 1) * ((double) maxZ - minZ + 1));
    }

    private static void requireInWorld(ServerLevel level, BlockPos pos) {
        if (!level.isInWorldBounds(pos)) {
            throw new IllegalArgumentException("(" + pos.toShortString() + ") is outside the world; y must be "
                    + level.getMinY() + ".." + level.getMaxY() + ".");
        }
    }

    private void requireBoxUsable(ServerLevel level, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        requireInWorld(level, new BlockPos(minX, minY, minZ));
        requireInWorld(level, new BlockPos(maxX, maxY, maxZ));
        requireLoadable(level, chunksBetween(minX, minZ, maxX, maxZ));
    }

    private static Stream<ChunkPos> chunksBetween(int minX, int minZ, int maxX, int maxZ) {
        return ChunkPos.rangeClosed(ChunkPos.containing(new BlockPos(minX, 0, minZ)), ChunkPos.containing(new BlockPos(maxX, 0, maxZ)));
    }

    /** Loading or generating many chunks in one call would freeze the game for everyone. */
    private void requireLoadable(ServerLevel level, Stream<ChunkPos> chunks) {
        long unloaded = chunks.distinct().filter(c -> !level.hasChunk(c.x(), c.z())).count();
        if (unloaded > config.maxUnloadedChunks) {
            throw new IllegalArgumentException("This touches " + unloaded + " chunks that are not loaded (maxUnloadedChunks is "
                    + config.maxUnloadedChunks + "). Use a smaller area or move a player closer first.");
        }
    }

    private ServerLevel resolveLevel(String dimensionId) {
        if (dimensionId == null || dimensionId.isBlank()) {
            ServerPlayer p = defaultPlayer();
            return p != null ? p.level() : server.overworld();
        }
        Identifier id = Identifier.tryParse(dimensionId.trim());
        if (id == null) {
            throw new IllegalArgumentException("Invalid dimension ID: " + dimensionId);
        }
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        ServerLevel level = server.getLevel(key);
        if (level == null) {
            throw new IllegalArgumentException("Unknown dimension: " + dimensionId);
        }
        return level;
    }

    private BlockState parseBlockState(ServerLevel level, String spec) {
        try {
            var lookup = level.registryAccess().lookupOrThrow(Registries.BLOCK);
            return BlockStateParser.parseForBlock(lookup, spec.trim(), false).blockState();
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid blockstate '" + spec + "': " + e.getMessage(), e);
        }
    }

    private static Style parseStyleColor(String colorName) {
        if (colorName == null || colorName.isBlank()) {
            return Style.EMPTY;
        }
        var parsed = TextColor.parseColor(colorName.trim());
        return parsed.result().map(Style.EMPTY::withColor).orElse(Style.EMPTY);
    }

    private static JsonObject toolDef(String name, String description, JsonObject inputSchema) {
        JsonObject t = new JsonObject();
        t.addProperty("name", name);
        t.addProperty("description", description);
        t.add("inputSchema", inputSchema);
        return t;
    }

    private static JsonObject schema(Map<String, JsonObject> props, List<String> required) {
        JsonObject s = new JsonObject();
        s.addProperty("type", "object");
        JsonObject properties = new JsonObject();
        props.forEach(properties::add);
        s.add("properties", properties);
        if (!required.isEmpty()) {
            JsonArray req = new JsonArray();
            required.forEach(req::add);
            s.add("required", req);
        }
        return s;
    }

    private static JsonObject prop(String type, String description) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("description", description);
        return p;
    }

    private static int reqInt(JsonObject o, String key) {
        if (!o.has(key)) throw new IllegalArgumentException("Missing required integer parameter: " + key);
        return o.get(key).getAsInt();
    }

    private static double reqDouble(JsonObject o, String key) {
        if (!o.has(key)) throw new IllegalArgumentException("Missing required number parameter: " + key);
        return o.get(key).getAsDouble();
    }

    private static String reqString(JsonObject o, String key) {
        if (!o.has(key)) throw new IllegalArgumentException("Missing required string parameter: " + key);
        return o.get(key).getAsString();
    }

    private static String optString(JsonObject o, String key) {
        return (o.has(key) && !o.get(key).isJsonNull()) ? o.get(key).getAsString() : null;
    }

    private static int optInt(JsonObject o, String key, int def) {
        return (o.has(key) && !o.get(key).isJsonNull()) ? o.get(key).getAsInt() : def;
    }

    private static double optDouble(JsonObject o, String key, double def) {
        return (o.has(key) && !o.get(key).isJsonNull()) ? o.get(key).getAsDouble() : def;
    }

    private static boolean optBool(JsonObject o, String key, boolean def) {
        return (o.has(key) && !o.get(key).isJsonNull()) ? o.get(key).getAsBoolean() : def;
    }

    public record ToolCallResult(String text, boolean isError) {
        public static ToolCallResult ok(String text) {
            return new ToolCallResult(text, false);
        }

        public static ToolCallResult error(String text) {
            return new ToolCallResult(text, true);
        }
    }
}
