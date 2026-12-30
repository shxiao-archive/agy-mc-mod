package com.agy.mc.mcp.tools;

import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class WorldTools extends ToolSet {
    /** @param blockEntity what the block held (chest contents, sign text), or null if the build left that in place */
    private record BlockSnapshot(ResourceKey<Level> dimension, BlockPos pos, BlockState previousState, CompoundTag blockEntity) {}

    private record Placement(BlockPos pos, BlockState state) {}

    private record Original(BlockState state, BlockEntity entity, CompoundTag contents) {}

    private static final int MAX_UNDO_HISTORY = 20;

    private final Map<String, Deque<List<BlockSnapshot>>> undoStacks = new HashMap<>();

    public WorldTools(ToolEnv env) {
        super(env);
    }

    @Override
    public List<McpTool> tools() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool(
                "get_server_status",
                "Get Minecraft server status: online players, TPS/MSPT, world time, weather, difficulty, and dimensions.",
                schema(Map.of(), List.of()),
                args -> runOnServer(() -> toolServerStatus())
        ));
        tools.add(new McpTool(
                "get_block_at",
                "Read the exact block ID and blockstate properties at a specific (x, y, z) coordinate.",
                schema(Map.of(
                        "x", prop("integer", "Block X coordinate"),
                        "y", prop("integer", "Block Y coordinate"),
                        "z", prop("integer", "Block Z coordinate"),
                        "dimension", prop("string", "Dimension ID, e.g. minecraft:overworld, minecraft:the_nether, minecraft:the_end. Defaults to where the player who owns this terminal is.")
                ), List.of("x", "y", "z")),
                args -> runOnServer(() -> toolGetBlockAt(args))
        ));
        tools.add(new McpTool(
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
                ), List.of("x1", "y1", "z1", "x2", "y2", "z2")),
                args -> runOnServer(() -> toolGetBlocksInArea(args))
        ));
        tools.add(new McpTool(
                "get_nearby_entities",
                "List entities (players, mobs, items, etc.) within a radius around a coordinate or a player.",
                schema(Map.of(
                        "player", prop("string", "Center around this player (alternative to x/y/z; defaults to the player who owns this terminal)"),
                        "x", prop("number", "Center X (if player not specified)"),
                        "y", prop("number", "Center Y (if player not specified)"),
                        "z", prop("number", "Center Z (if player not specified)"),
                        "radius", prop("number", "Search radius in blocks (default 24, max 128)"),
                        "dimension", prop("string", "Optional dimension ID")
                ), List.of()),
                args -> runOnServer(() -> toolGetNearbyEntities(args))
        ));
        tools.add(new McpTool(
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
                ), List.of("block")),
                args -> runOnServer(() -> toolFindBlocks(args))
        ));
        tools.add(new McpTool(
                "set_block",
                "Place a single block at (x, y, z). Supports full blockstate syntax like minecraft:oak_stairs[facing=north]. Recorded in undo stack.",
                schema(Map.of(
                        "x", prop("integer", "Block X"),
                        "y", prop("integer", "Block Y"),
                        "z", prop("integer", "Block Z"),
                        "block", prop("string", "Block ID/state, e.g. minecraft:stone or minecraft:oak_log[axis=y]"),
                        "dimension", prop("string", "Optional dimension ID")
                ), List.of("x", "y", "z", "block")),
                args -> runOnServer(() -> toolSetBlock(args))
        ));
        tools.add(new McpTool(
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
                ), List.of("x1", "y1", "z1", "x2", "y2", "z2", "block")),
                args -> runOnServer(() -> toolFillBlocks(args))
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
        tools.add(new McpTool(
                "build_structure",
                "Batch-place multiple blocks in one operation. Everything is checked first, so an invalid entry places nothing (recorded as a single undoable step). Best tool for building houses, bridges, statues, redstone, etc.",
                schema(buildProps, List.of("blocks")),
                args -> runOnServer(() -> toolBuildStructure(args))
        ));
        tools.add(new McpTool(
                "undo_last_build",
                "Revert this player's most recent set_block, fill_blocks, or build_structure operation, including chest contents it replaced.",
                schema(Map.of(), List.of()),
                args -> runOnServer(() -> toolUndoLastBuild())
        ));
        return tools;
    }

    private ToolCallResult toolServerStatus() {
        JsonObject out = new JsonObject();
        out.addProperty("minecraftVersion", server.getServerVersion());
        out.addProperty("tickCount", server.getTickCount());
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
        double tps = mspt <= 50.0 ? 20.0 : Math.min(20.0, 1000.0 / mspt);
        out.addProperty("mspt", round(mspt));
        out.addProperty("tps", round(tps));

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
            po.addProperty("x", round(p.getX()));
            po.addProperty("y", round(p.getY()));
            po.addProperty("z", round(p.getZ()));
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
        return ToolCallResult.json(out);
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
        return ToolCallResult.json(out);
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
        return ToolCallResult.json(out);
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
            eo.addProperty("type", typeId(e));
            eo.addProperty("name", e.getName().getString());
            eo.addProperty("uuid", e.getStringUUID());
            eo.addProperty("x", round(e.getX()));
            eo.addProperty("y", round(e.getY()));
            eo.addProperty("z", round(e.getZ()));
            eo.addProperty("distance", round(Math.sqrt(e.distanceToSqr(cx, cy, cz))));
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
        return ToolCallResult.json(out);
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
            o.addProperty("distance", round(Math.sqrt(fb.distSq())));
            o.addProperty("block", fb.blockId());
            arr.add(o);
        }

        JsonObject out = new JsonObject();
        out.addProperty("query", query);
        out.addProperty("dimension", level.dimension().identifier().toString());
        out.addProperty("radius", radius);
        out.addProperty("totalMatches", matches.size());
        out.add("blocks", arr);
        return ToolCallResult.json(out);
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
        return ToolCallResult.json(out);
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
        return ToolCallResult.json(out);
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
        return ToolCallResult.json(out);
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
        return ToolCallResult.json(out);
    }
}
