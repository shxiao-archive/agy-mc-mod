package com.agy.mc.mcp.tools;

import com.agy.mc.agent.ClientLink;
import com.agy.mc.agent.RunningCalls;
import com.agy.mc.config.AgyConfig;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ServerThread;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** A group of related tools, with the lookups and argument checks they share. */
public abstract class ToolSet {
    /** Below the 60 s after which agy gives up on a tool call. */
    protected static final int MAX_WAIT_SECONDS = 45;
    protected static final String PLAYER_DESC = "Target player username (defaults to the player who owns this terminal)";

    /** What a client without UnionClef answers to requests that need it. */
    private static final String NO_UNIONCLEF = "no_unionclef";
    protected static final String UNIONCLEF_HINT = "The player's game has no working UnionClef mod, which does all walking, mining, fighting and crafting. "
            + "Tell the player: put unionclef-1.0.1+26.2.jar into the mods folder of their game, next to agy-terminal 3.0 or newer, remove a separate "
            + "baritone-api-fabric jar (UnionClef brings its own Baritone), and restart the game. Download: "
            + "https://github.com/smallduuude/unionclef-26.3-native/releases/tag/v1.0.1-26.2 . Until then teleport_player and the tools for "
            + "blocks, items and commands still work.";
    protected static final String CLIENT_HINT = "This player's game has no agy-terminal 3.0 or newer, so it takes no orders. A real player needs the mod "
            + "in the mods folder of their own game; for a Carpet fake player use run_command 'player <name> ...'.";

    protected final ToolEnv env;
    protected final MinecraftServer server;
    protected final AgyConfig config;

    protected ToolSet(ToolEnv env) {
        this.env = env;
        this.server = env.server();
        this.config = env.config();
    }

    public abstract List<McpTool> tools();

    protected <T> T runOnServer(Supplier<T> task) {
        return server.isSameThread() ? task.get() : ServerThread.runOn(server, task, 15, 30);
    }

    protected static String caller() {
        return ServerThread.caller();
    }

    /** Asks the player's game client to do something. */
    protected CompletableFuture<ClientLink.Reply> askClient(String playerName, String op, JsonObject args) {
        return runOnServer(() -> {
            ServerPlayer player = requirePlayer(playerName);
            if (!ClientLink.supports(player)) throw new IllegalArgumentException(CLIENT_HINT);
            return env.link().send(player, op, args);
        });
    }

    /** The client's answer, or null if it did not come in time. */
    protected static ClientLink.Reply await(CompletableFuture<ClientLink.Reply> pending, double seconds) {
        try {
            return pending.get((long) (seconds * 1000), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e.getCause().getMessage(), e.getCause());
        }
    }

    /**
     * Runs a long task on the player's client. The result has a "status" of finished or, after the wait, running; the end of
     * a running task then becomes an event.
     * @param label names the task in that event
     */
    protected JsonObject runTask(String playerName, String op, JsonObject args, double maxSeconds, double waitSeconds, String label) {
        args.addProperty("maxTicks", (int) (maxSeconds * 20));
        CompletableFuture<ClientLink.Reply> pending = askClient(playerName, op, args);
        CompletableFuture<ClientLink.Reply> first = pending;
        RunningCalls.Call call = ServerThread.call();
        if (op.equals("command") && call != null) { // UnionClef defends itself and goes on, but the model should hear about danger at once
            first = pending.applyToEither(call.danger().thenApply(danger -> (ClientLink.Reply) null), reply -> reply);
        }
        ClientLink.Reply reply = await(first, Math.max(1.5, waitSeconds)); // even without a wait, refusals should show
        JsonObject out = new JsonObject();
        if (reply == null) {
            pending.thenAccept(late -> {
                String reason = late.error() != null ? late.error() : late.json().get("reason").getAsString();
                if (!reason.equals("replaced") && !reason.equals("cancelled")) {
                    addTaskEvent(playerName, label + " ended: " + reason);
                }
            });
            out.addProperty("status", "running");
            return out;
        }
        if (NO_UNIONCLEF.equals(reply.error())) throw new IllegalArgumentException(UNIONCLEF_HINT);
        if (reply.error() != null) throw new IllegalArgumentException(reply.error());
        out.addProperty("status", "finished");
        reply.json().entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
        return out;
    }

    /** Tells the player's agent about the end of something it no longer waits for. */
    protected void addTaskEvent(String playerName, String text) {
        server.execute(() -> {
            ServerPlayer player = server.getPlayerList().getPlayerByName(playerName);
            if (player != null) env.events().add(player.getUUID(), "task", text, true);
        });
    }

    /** @return false if the call has to end now */
    protected static boolean sleep(long millis) {
        try {
            RunningCalls.Call call = ServerThread.call();
            if (call != null) return call.sleep(millis);
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Call after a walk, before doing what the walk was for. */
    protected static void endIfInterrupted() {
        if (ServerThread.call() != null && ServerThread.call().emergency() != null) throw new RunningCalls.Interrupted();
    }

    protected static double waitSeconds(JsonObject args, String key, double def) {
        return Math.max(0, Math.min(MAX_WAIT_SECONDS, optDouble(args, key, def)));
    }

    /** The exact name of the player a call is about. */
    protected String playerName(JsonObject args) {
        return runOnServer(() -> requirePlayer(optString(args, "player")).getName().getString());
    }

    protected Vec3 addPosition(JsonObject out, String playerName) {
        Vec3 at = runOnServer(() -> requirePlayer(playerName).position());
        out.addProperty("x", round(at.x));
        out.addProperty("y", round(at.y));
        out.addProperty("z", round(at.z));
        return at;
    }

    /** The block at the crosshair, or null. */
    protected static BlockPos blockInSight(ServerPlayer player, double range) {
        BlockHitResult hit = lookFor(player, range);
        return hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos() : null;
    }

    protected static BlockHitResult lookFor(ServerPlayer player, double range) {
        Vec3 eye = player.getEyePosition();
        return player.level().clip(new ClipContext(eye, eye.add(player.getLookAngle().scale(range)),
                ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
    }

    protected ServerPlayer requirePlayer(String name) {
        ServerPlayer player = resolvePlayer(name);
        if (player == null) {
            throw new IllegalArgumentException("No matching online player found.");
        }
        return player;
    }

    /** Living things around the player that match the call's uuid or entityType, nearest first. */
    protected static List<Entity> findEntities(ServerPlayer player, double range, JsonObject args, Predicate<Entity> otherwise) {
        String uuid = optString(args, "uuid");
        String type = optString(args, "entityType");
        List<Entity> found = player.level().getEntities(player, player.getBoundingBox().inflate(range), e -> {
            if (!e.isAlive()) return false;
            if (uuid != null && !uuid.isBlank()) {
                return e.getStringUUID().equalsIgnoreCase(uuid.trim());
            }
            if (type != null && !type.isBlank()) {
                return typeId(e).equalsIgnoreCase(withNamespace(type));
            }
            return otherwise.test(e);
        });
        found.sort(Comparator.comparingDouble(e -> e.distanceToSqr(player)));
        return found;
    }

    protected static String typeId(Entity entity) {
        return BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
    }

    protected static String itemId(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    protected static String describe(ItemStack stack) {
        return stack.isEmpty() ? "empty" : itemId(stack) + " x" + stack.getCount();
    }

    protected static String withNamespace(String id) {
        String clean = id.trim().toLowerCase(java.util.Locale.ROOT);
        return clean.contains(":") ? clean : "minecraft:" + clean;
    }

    protected static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    /** Puts the item from one of the 36 main inventory slots into the player's hand. */
    protected static void equip(ServerPlayer player, int slot) {
        Inventory inv = player.getInventory();
        int hotbar = slot < 9 ? slot : inv.getSelectedSlot();
        if (slot != hotbar) {
            ItemStack old = inv.getItem(hotbar);
            inv.setItem(hotbar, inv.getItem(slot));
            inv.setItem(slot, old);
        }
        inv.setSelectedSlot(hotbar);
        player.connection.send(new ClientboundSetHeldSlotPacket(hotbar));
        player.inventoryMenu.broadcastChanges();
    }

    /** How many of each item the player carries, by item ID. */
    protected static Map<String, Integer> countItems(ServerPlayer player) {
        Map<String, Integer> counts = new TreeMap<>();
        Inventory inv = player.getInventory();
        for (int slot = 0; slot < inv.getContainerSize(); slot++) {
            ItemStack stack = inv.getItem(slot);
            if (!stack.isEmpty()) counts.merge(itemId(stack), stack.getCount(), Integer::sum);
        }
        return counts;
    }

    protected static JsonObject toJson(Map<String, Integer> counts) {
        JsonObject out = new JsonObject();
        counts.forEach(out::addProperty);
        return out;
    }

    /** Closest loaded block around the player that passes the test, or null. */
    protected static BlockPos findNearestBlock(ServerPlayer player, int radius, Predicate<BlockPos> test) {
        ServerLevel level = player.level();
        return BlockPos.findClosestMatch(player.blockPosition(), radius, Math.min(radius, 8),
                pos -> level.isInWorldBounds(pos) && level.hasChunk(pos.getX() >> 4, pos.getZ() >> 4) && test.test(pos))
                .map(BlockPos::immutable).orElse(null);
    }

    protected static void addPos(JsonObject out, BlockPos pos) {
        out.addProperty("x", pos.getX());
        out.addProperty("y", pos.getY());
        out.addProperty("z", pos.getZ());
    }

    /** The named player, or by default the one who owns the calling terminal. Null if they are not online. */
    protected ServerPlayer resolvePlayer(String name) {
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

    protected ServerPlayer defaultPlayer() {
        String caller = caller();
        if (caller != null) {
            return server.getPlayerList().getPlayerByName(caller);
        }
        List<ServerPlayer> online = server.getPlayerList().getPlayers();
        return online.size() == 1 ? online.getFirst() : null;
    }

    protected static long volume(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        // Through double, so that huge boxes saturate instead of overflowing past the limit check.
        return (long) (((double) maxX - minX + 1) * ((double) maxY - minY + 1) * ((double) maxZ - minZ + 1));
    }

    protected static void requireInWorld(ServerLevel level, BlockPos pos) {
        if (!level.isInWorldBounds(pos)) {
            throw new IllegalArgumentException("(" + pos.toShortString() + ") is outside the world; y must be "
                    + level.getMinY() + ".." + level.getMaxY() + ".");
        }
    }

    protected void requireBoxUsable(ServerLevel level, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        requireInWorld(level, new BlockPos(minX, minY, minZ));
        requireInWorld(level, new BlockPos(maxX, maxY, maxZ));
        requireLoadable(level, chunksBetween(minX, minZ, maxX, maxZ));
    }

    protected static Stream<ChunkPos> chunksBetween(int minX, int minZ, int maxX, int maxZ) {
        return ChunkPos.rangeClosed(ChunkPos.containing(new BlockPos(minX, 0, minZ)), ChunkPos.containing(new BlockPos(maxX, 0, maxZ)));
    }

    /** Loading or generating many chunks in one call would freeze the game for everyone. */
    protected void requireLoadable(ServerLevel level, Stream<ChunkPos> chunks) {
        long unloaded = chunks.distinct().filter(c -> !level.hasChunk(c.x(), c.z())).count();
        if (unloaded > config.maxUnloadedChunks) {
            throw new IllegalArgumentException("This touches " + unloaded + " chunks that are not loaded (maxUnloadedChunks is "
                    + config.maxUnloadedChunks + "). Use a smaller area or move a player closer first.");
        }
    }

    protected ServerLevel resolveLevel(String dimensionId) {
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

    protected BlockState parseBlockState(ServerLevel level, String spec) {
        try {
            var lookup = level.registryAccess().lookupOrThrow(Registries.BLOCK);
            return BlockStateParser.parseForBlock(lookup, spec.trim(), false).blockState();
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid blockstate '" + spec + "': " + e.getMessage(), e);
        }
    }

    protected static JsonObject schema(Map<String, JsonObject> props, List<String> required) {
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

    protected static JsonObject prop(String type, String description) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("description", description);
        return p;
    }

    protected static int reqInt(JsonObject o, String key) {
        if (!o.has(key)) throw new IllegalArgumentException("Missing required integer parameter: " + key);
        return o.get(key).getAsInt();
    }

    protected static double reqDouble(JsonObject o, String key) {
        if (!o.has(key)) throw new IllegalArgumentException("Missing required number parameter: " + key);
        return o.get(key).getAsDouble();
    }

    protected static String reqString(JsonObject o, String key) {
        if (!o.has(key)) throw new IllegalArgumentException("Missing required string parameter: " + key);
        return o.get(key).getAsString();
    }

    protected static String optString(JsonObject o, String key) {
        return (o.has(key) && !o.get(key).isJsonNull()) ? o.get(key).getAsString() : null;
    }

    /** A list given as a JSON array or as comma-separated text. */
    protected static List<String> optStrings(JsonObject o, String key) {
        if (!o.has(key) || o.get(key).isJsonNull()) return List.of();
        Stream<String> parts = o.get(key).isJsonArray()
                ? o.getAsJsonArray(key).asList().stream().map(JsonElement::getAsString)
                : Stream.of(o.get(key).getAsString().split(","));
        return parts.map(String::trim).filter(part -> !part.isEmpty()).toList();
    }

    protected static int optInt(JsonObject o, String key, int def) {
        return (o.has(key) && !o.get(key).isJsonNull()) ? o.get(key).getAsInt() : def;
    }

    protected static double optDouble(JsonObject o, String key, double def) {
        return (o.has(key) && !o.get(key).isJsonNull()) ? o.get(key).getAsDouble() : def;
    }

    protected static boolean optBool(JsonObject o, String key, boolean def) {
        return (o.has(key) && !o.get(key).isJsonNull()) ? o.get(key).getAsBoolean() : def;
    }
}
