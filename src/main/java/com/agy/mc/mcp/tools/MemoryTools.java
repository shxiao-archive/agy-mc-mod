package com.agy.mc.mcp.tools;

import com.agy.mc.AgyTerminalMod;
import com.agy.mc.agent.WorldMemory;
import com.agy.mc.agent.WorldMemory.Container;
import com.agy.mc.agent.WorldMemory.Notes;
import com.agy.mc.agent.WorldMemory.Waypoint;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** What the agent wrote down in this world, also in earlier sessions. */
public final class MemoryTools extends ToolSet {
    private static final int MAX_LISTED = 50;

    public MemoryTools(ToolEnv env) {
        super(env);
    }

    @Override
    public List<McpTool> tools() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool(
                "manage_waypoints",
                "Named places that are kept across sessions, per player and world. Look here before you ask where something is, and save places that will be needed again: home, mines, portals, farms.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "action", prop("string", "list (default, nearest first), save or delete"),
                        "name", prop("string", "Name of the place, for save and delete. Saving a name again replaces it."),
                        "note", prop("string", "What is there, for save"),
                        "query", prop("string", "List only places with this text in their name or note"),
                        "x", prop("integer", "X to save (default: where the player stands)"),
                        "y", prop("integer", "Y to save"),
                        "z", prop("integer", "Z to save"),
                        "dimension", prop("string", "Dimension ID to save (default: the player's)")
                ), List.of()),
                args -> runOnServer(() -> toolWaypoints(args))
        ));
        tools.add(new McpTool(
                "find_stored_items",
                "Which chests and other containers hold an item, from memory and without walking there. Knows every container that manage_container looked into, in this and in earlier sessions, as it was then.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "item", prop("string", "Exact item ID (minecraft:iron_ingot) or part of it ('iron'). Omit to list all known containers.")
                ), List.of()),
                args -> runOnServer(() -> toolFindStored(args))
        ));
        return tools;
    }

    private ToolCallResult toolWaypoints(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
        Notes notes = env.memory().read(player.getUUID());
        String action = optString(args, "action") == null ? "list" : optString(args, "action").trim().toLowerCase(Locale.ROOT);
        JsonObject out = new JsonObject();
        switch (action) {
            case "list" -> {
                String query = optString(args, "query") == null ? "" : optString(args, "query").trim().toLowerCase(Locale.ROOT);
                List<Waypoint> found = notes.waypoints.values().stream()
                        .filter(w -> (w.name() + "\n" + w.note()).toLowerCase(Locale.ROOT).contains(query))
                        .sorted(Comparator.comparingDouble(w -> distance(player, w.dimension(), w.x(), w.y(), w.z()))).toList();
                out.addProperty("found", found.size());
                JsonArray list = new JsonArray();
                found.stream().limit(MAX_LISTED).forEach(w -> list.add(describe(player, w)));
                out.add("waypoints", list);
            }
            case "save" -> {
                String name = waypointName(args);
                boolean here = !args.has("x") && !args.has("y") && !args.has("z");
                ServerLevel level = here ? player.level() : optString(args, "dimension") == null ? player.level() : resolveLevel(optString(args, "dimension"));
                BlockPos at = here ? player.blockPosition() : new BlockPos(reqInt(args, "x"), reqInt(args, "y"), reqInt(args, "z"));
                requireInWorld(level, at);
                String note = optString(args, "note") == null ? "" : optString(args, "note").trim();
                Waypoint saved = new Waypoint(name, note, level.dimension().identifier().toString(), at.getX(), at.getY(), at.getZ(), System.currentTimeMillis());
                Waypoint old = notes.waypoints.put(name.toLowerCase(Locale.ROOT), saved);
                env.memory().write(player.getUUID(), notes);
                out.add("saved", describe(player, saved));
                if (old != null) out.add("replaced", describe(player, old));
            }
            case "delete" -> {
                Waypoint old = notes.waypoints.remove(waypointName(args).toLowerCase(Locale.ROOT));
                if (old == null) return ToolCallResult.error("No waypoint has this name. Known: " + String.join(", ", notes.waypoints.keySet()));
                env.memory().write(player.getUUID(), notes);
                out.add("deleted", describe(player, old));
            }
            default -> {
                return ToolCallResult.error("Unsupported action: " + action + " (use list, save or delete)");
            }
        }
        return ToolCallResult.json(out);
    }

    private static String waypointName(JsonObject args) {
        String name = reqString(args, "name").trim();
        if (name.isEmpty() || name.length() > 64) throw new IllegalArgumentException("A name has 1 to 64 characters.");
        return name;
    }

    private static JsonObject describe(ServerPlayer player, Waypoint w) {
        JsonObject out = new JsonObject();
        out.addProperty("name", w.name());
        if (!w.note().isEmpty()) out.addProperty("note", w.note());
        addPlace(out, player, w.dimension(), w.x(), w.y(), w.z());
        return out;
    }

    private static void addPlace(JsonObject out, ServerPlayer player, String dimension, int x, int y, int z) {
        out.addProperty("dimension", dimension);
        addPos(out, new BlockPos(x, y, z));
        double distance = distance(player, dimension, x, y, z);
        if (distance < Double.MAX_VALUE) out.addProperty("distance", Math.round(distance));
    }

    /** Places in other dimensions come last. */
    private static double distance(ServerPlayer player, String dimension, int x, int y, int z) {
        return player.level().dimension().identifier().toString().equals(dimension)
                ? Math.sqrt(player.distanceToSqr(Vec3.atBottomCenterOf(new BlockPos(x, y, z)))) : Double.MAX_VALUE;
    }

    private ToolCallResult toolFindStored(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
        Notes notes = env.memory().read(player.getUUID());
        if (notes.containers.entrySet().removeIf(e -> isGone(e.getKey(), e.getValue()))) env.memory().write(player.getUUID(), notes);

        String item = optString(args, "item") == null ? "" : optString(args, "item").trim().toLowerCase(Locale.ROOT);
        int total = 0;
        List<Container> found = new ArrayList<>();
        for (Container c : notes.containers.values()) {
            int count = matching(c, item).values().stream().mapToInt(Integer::intValue).sum();
            if (count > 0 || item.isEmpty()) found.add(c);
            total += count;
        }
        found.sort(Comparator.comparingDouble(c -> distance(player, c.dimension(), c.x(), c.y(), c.z())));

        JsonObject out = new JsonObject();
        out.addProperty("totalItems", total);
        out.addProperty("found", found.size());
        out.addProperty("knownContainers", notes.containers.size());
        JsonArray list = new JsonArray();
        for (Container c : found.subList(0, Math.min(MAX_LISTED, found.size()))) {
            JsonObject o = new JsonObject();
            o.addProperty("container", c.block());
            addPlace(o, player, c.dimension(), c.x(), c.y(), c.z());
            o.add("items", toJson(matching(c, item)));
            o.addProperty("freeSlots", c.freeSlots());
            o.addProperty("minutesAgo", (System.currentTimeMillis() - c.seenAt()) / 60_000);
            list.add(o);
        }
        out.add("containers", list);
        return ToolCallResult.json(out);
    }

    private static Map<String, Integer> matching(Container container, String item) {
        Map<String, Integer> out = new TreeMap<>(container.items());
        out.keySet().removeIf(id -> item.contains(":") ? !id.equals(item) : !id.contains(item));
        return out;
    }

    /** Whether the container was broken, or became half of a double chest. Unknown while nobody is near it. */
    private boolean isGone(String key, Container c) {
        BlockPos pos = new BlockPos(c.x(), c.y(), c.z());
        ServerLevel level = null;
        for (ServerLevel l : server.getAllLevels()) {
            if (l.dimension().identifier().toString().equals(c.dimension())) level = l;
        }
        return level != null && level.isLoaded(pos) && (!BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString().equals(c.block())
                || !key.equals(key(level, pos)));
    }

    /** Both halves of a double chest are one container, and so are all ender chests. */
    private static String key(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.is(Blocks.ENDER_CHEST)) return "ender_chest";
        BlockPos at = pos;
        if (state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            BlockPos other = ChestBlock.getConnectedBlockPos(pos, state);
            if (other.compareTo(pos) < 0) at = other;
        }
        return level.dimension().identifier() + " " + at.getX() + " " + at.getY() + " " + at.getZ();
    }

    /** Writes down what is in a container that was just open. Its own trouble never fails the work that was done there. */
    static void remember(ToolEnv env, ServerPlayer player, BlockPos pos, Map<String, Integer> items, long freeSlots) {
        try {
            Notes notes = env.memory().read(player.getUUID());
            ServerLevel level = player.level();
            notes.containers.put(key(level, pos), new Container(BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString(),
                    level.dimension().identifier().toString(), pos.getX(), pos.getY(), pos.getZ(), items, freeSlots, System.currentTimeMillis()));
            env.memory().write(player.getUUID(), notes);
        } catch (IllegalStateException e) {
            AgyTerminalMod.LOGGER.warn("Could not remember the container at {}", pos.toShortString(), e);
        }
    }
}
