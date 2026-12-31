package com.agy.mc.mcp.tools;

import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public final class WorldTools extends ToolSet {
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
                "Place a single block at (x, y, z). Supports full blockstate syntax like minecraft:oak_stairs[facing=north]. For more than a few blocks, or to be able to undo, use WorldEdit through run_command.",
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
                "list_schematics",
                "WorldEdit schematics on this server that can be built, with their size in blocks. Then use run_command: '//schem load <name>' with the ending of the name, '//rotate 90', '//paste -n' to select where it would go, '//paste -a' to build it.",
                schema(Map.of("query", prop("string", "Only names with this text")), List.of()),
                this::toolListSchematics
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

    private ToolCallResult toolListSchematics(JsonObject args) {
        // shortcut: WorldEdit's default folder, read schematic-save-dir from worldedit.properties if a server changes it
        Path folder = FabricLoader.getInstance().getConfigDir().resolve("worldedit").resolve("schematics");
        String query = optString(args, "query") == null ? "" : optString(args, "query").trim().toLowerCase();
        JsonArray list = new JsonArray();
        if (Files.isDirectory(folder)) {
            try (Stream<Path> files = Files.walk(folder)) {
                files.filter(Files::isRegularFile).sorted().forEach(file -> {
                    String name = folder.relativize(file).toString().replace('\\', '/');
                    if (list.size() < 100 && name.toLowerCase().contains(query)) list.add(describeSchematic(name, file));
                });
            } catch (IOException e) {
                return ToolCallResult.error("Could not read " + folder + ": " + e.getMessage());
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("folder", folder.toString());
        out.addProperty("worldEdit", FabricLoader.getInstance().isModLoaded("worldedit"));
        out.add("schematics", list);
        return ToolCallResult.json(out);
    }

    /** Reads only the size, and leaves the blocks to WorldEdit. */
    static JsonObject describeSchematic(String name, Path file) {
        JsonObject out = new JsonObject();
        out.addProperty("name", name);
        try {
            CollectFields fields = new CollectFields(Stream.of("Width", "Height", "Length").flatMap(side -> Stream.of(
                    new FieldSelector(ShortTag.TYPE, side), new FieldSelector("Schematic", ShortTag.TYPE, side))).toArray(FieldSelector[]::new));
            NbtIo.parseCompressed(file, fields, NbtAccounter.unlimitedHeap());
            CompoundTag root = (CompoundTag) fields.getResult();
            CompoundTag size = root.getCompound("Schematic").orElse(root); // since version 3 everything is one level deeper
            out.addProperty("sizeX", size.getShort("Width").orElseThrow() & 0xFFFF);
            out.addProperty("sizeY", size.getShort("Height").orElseThrow() & 0xFFFF);
            out.addProperty("sizeZ", size.getShort("Length").orElseThrow() & 0xFFFF);
        } catch (IOException | RuntimeException e) {
            out.addProperty("size", "unknown, this may not be a schematic");
        }
        return out;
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
        out.addProperty("changed", level.setBlock(pos, targetState, Block.UPDATE_ALL));
        out.addProperty("dimension", level.dimension().identifier().toString());
        out.addProperty("placed", BlockStateParser.serialize(targetState));
        out.addProperty("previous", BlockStateParser.serialize(prev));
        out.addProperty("x", x);
        out.addProperty("y", y);
        out.addProperty("z", z);
        return ToolCallResult.json(out);
    }
}
