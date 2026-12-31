package com.agy.mc.mcp.tools;

import com.agy.mc.agent.ClientLink;
import com.agy.mc.agent.EventFeed;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/** What the agent can perceive: state, pictures and events. */
public final class VisionTools extends ToolSet {
    public VisionTools(ToolEnv env) {
        super(env);
    }

    @Override
    public List<McpTool> tools() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool(
                "get_situational_state",
                "Everything that matters right now in one call: position, health, food, armor, held item, carried items, what the player looks at, dangers, nearby mobs, players and useful blocks, time and weather, and what the AI is doing. Start here, and use it to check results.",
                schema(Map.of("player", prop("string", PLAYER_DESC)), List.of()),
                this::toolSituationalState
        ));
        tools.add(new McpTool(
                "capture_pov",
                "Returns a picture: what the player sees right now, or with x, y and z a view of that place from outside and slightly above, to check a build. "
                        + "The outside view moves only the camera, for less than a second, and is for ops, creative and spectator mode. For facts the other tools are faster.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "x", prop("number", "Look at this place from outside: X of its middle, at most " + MAX_VIEW_RANGE + " blocks from the player"),
                        "y", prop("number", "Y of its middle"),
                        "z", prop("number", "Z of its middle"),
                        "side", prop("string", "Where the camera is: " + String.join(", ", SIDES.keySet()) + " (default south_east)"),
                        "distance", prop("number", "Blocks from the camera to the place (default 16, 3 to 48). Take about twice the size of the build."),
                        "marks", prop("boolean", "Number the visible mobs, players and vehicles in the picture and list them with uuid (default false)"),
                        "maxWidth", prop("integer", "Longest side in pixels (default 768, 128 to 1280)")
                ), List.of()),
                this::toolCapturePov
        ));
        tools.add(new McpTool(
                "get_recent_events",
                "What happened to the player lately: finished tasks, damage, low health, hostile mobs, chat messages for the agent. Pass the last 'seq' as 'since' to get only news, and waitSeconds to wait for some.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "since", prop("integer", "Only events after this seq (default 0: all that are kept, up to 100)"),
                        "types", prop("string", "Only these types, separated by commas: task, damaged, low_health, died, hostile_nearby, player_stop, owner_message, chat_mention"),
                        "waitSeconds", prop("number", "If there is nothing new, wait this long for the next event (default 0, max " + MAX_WAIT_SECONDS + ")")
                ), List.of()),
                this::toolRecentEvents
        ));
        tools.add(new McpTool(
                "watch_events",
                "Turn on or off that events are typed into the player's agy terminal as they happen, so the agent can react by itself (same as /agy auto on|off). Off by default; turn it on only when the user wants the agent to act on its own.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "enabled", prop("boolean", "true to start, false to stop")
                ), List.of("enabled")),
                args -> runOnServer(() -> toolWatchEvents(args))
        ));
        tools.add(new McpTool(
                "get_player_info",
                "Get detailed info for a player: exact position and rotation, dimension, health, food, gamemode, held item, inventory slot by slot, and the block they are looking at. For an overview use get_situational_state.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC)
                ), List.of()),
                args -> runOnServer(() -> toolPlayerInfo(args))
        ));
        return tools;
    }

    private static final int VIEW_RANGE = 24;
    /** The player's game only knows the chunks around them. */
    private static final int MAX_VIEW_RANGE = 64;
    /** Directions from the place to the camera, seen from above. */
    private static final Map<String, Vec3> SIDES = new LinkedHashMap<>();

    static {
        SIDES.put("north", new Vec3(0, 0, -1));
        SIDES.put("north_east", new Vec3(1, 0, -1));
        SIDES.put("east", new Vec3(1, 0, 0));
        SIDES.put("south_east", new Vec3(1, 0, 1));
        SIDES.put("south", new Vec3(0, 0, 1));
        SIDES.put("south_west", new Vec3(-1, 0, 1));
        SIDES.put("west", new Vec3(-1, 0, 0));
        SIDES.put("north_west", new Vec3(-1, 0, -1));
        SIDES.put("above", Vec3.ZERO);
    }

    /** Looks down at 30 degrees, and almost straight down from above, where the picture still needs an upper side: north. */
    static Vec3 cameraFor(Vec3 place, String side, double distance) {
        Vec3 direction = SIDES.get(side.trim().toLowerCase(Locale.ROOT).replaceAll("[ -]", "_"));
        if (direction == null) throw new IllegalArgumentException("Unknown side: " + side + " (use " + String.join(", ", SIDES.keySet()) + ")");
        Vec3 offset = direction == Vec3.ZERO ? new Vec3(0, 1, 0.01) : direction.normalize().add(0, Math.tan(Math.toRadians(30)), 0);
        return place.add(offset.normalize().scale(distance));
    }

    private ToolCallResult toolSituationalState(JsonObject args) {
        String player = playerName(args);
        var pending = runOnServer(() -> ClientLink.supports(requirePlayer(player))) ? askClient(player, "status", new JsonObject()) : null;
        JsonObject out = runOnServer(() -> describeSituation(requirePlayer(player)));
        ClientLink.Reply reply = pending == null ? null : await(pending, 3);
        if (reply != null && reply.error() == null) {
            out.add("client", reply.json());
        } else {
            out.addProperty("client", pending == null ? "no agy-terminal 3.0 or newer, so no movement, fighting or pictures" : "not answering");
        }
        return ToolCallResult.json(out);
    }

    private JsonObject describeSituation(ServerPlayer player) {
        ServerLevel level = player.level();
        BlockPos at = player.blockPosition();
        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("dimension", level.dimension().identifier().toString());
        addPos(out, at);
        out.addProperty("facing", player.getDirection().getName());
        out.addProperty("gamemode", player.gameMode().getName());
        out.addProperty("biome", level.getBiome(at).getRegisteredName());

        out.addProperty("health", round(player.getHealth()) + "/" + round(player.getMaxHealth()));
        out.addProperty("food", player.getFoodData().getFoodLevel() + "/20");
        out.addProperty("armor", player.getArmorValue());
        out.addProperty("xpLevel", player.experienceLevel);
        if (!player.getActiveEffects().isEmpty()) {
            out.addProperty("effects", player.getActiveEffects().stream().map(e -> e.getEffect().getRegisteredName()).collect(Collectors.joining(", ")));
        }

        Inventory inv = player.getInventory();
        out.addProperty("heldItem", describe(inv.getSelectedItem()));
        if (!player.getOffhandItem().isEmpty()) out.addProperty("offhand", describe(player.getOffhandItem()));
        JsonArray hotbar = new JsonArray();
        for (int i = 0; i < 9; i++) hotbar.add(describe(inv.getItem(i)));
        out.add("hotbar", hotbar);
        out.add("carrying", toJson(countItems(player)));
        out.addProperty("freeInventorySlots", inv.getNonEquipmentItems().stream().filter(ItemStack::isEmpty).count());
        JsonObject target = lookingAt(player);
        if (target != null) out.add("lookingAt", target);

        List<Entity> around = level.getEntities(player, player.getBoundingBox().inflate(VIEW_RANGE), Entity::isAlive);
        around.sort(Comparator.comparingDouble(e -> e.distanceToSqr(player)));
        JsonArray hostiles = new JsonArray();
        JsonArray players = new JsonArray();
        Map<String, Integer> others = new TreeMap<>();
        for (Entity e : around) {
            if (e instanceof Player && !e.isSpectator()) {
                players.add(e.getName().getString() + " at " + Math.round(e.distanceTo(player)) + " blocks");
            } else if (e instanceof Enemy && hostiles.size() < 10) {
                JsonObject mob = new JsonObject();
                mob.addProperty("type", typeId(e));
                mob.addProperty("distance", round(e.distanceTo(player)));
                addPos(mob, e.blockPosition());
                if (e instanceof LivingEntity living) mob.addProperty("health", round(living.getHealth()));
                if (e instanceof Mob m && m.getTarget() == player) mob.addProperty("huntingYou", true);
                mob.addProperty("uuid", e.getStringUUID());
                hostiles.add(mob);
            } else if (e instanceof ItemEntity item) {
                others.merge("dropped " + itemId(item.getItem()), item.getItem().getCount(), Integer::sum);
            } else {
                others.merge(typeId(e), 1, Integer::sum);
            }
        }
        out.add("dangers", dangers(player, level, at));
        out.add("hostiles", hostiles);
        if (!players.isEmpty()) out.add("players", players);
        out.add("otherEntities", toJson(others));
        out.add("usefulBlocks", usefulBlocks(player, level));

        out.addProperty("time", level.isBrightOutside() ? "day" : "night");
        out.addProperty("weather", level.isThundering() ? "thunder" : level.isRaining() ? "rain" : "clear");
        out.addProperty("light", level.getMaxLocalRawBrightness(at));

        List<EventFeed.Event> recent = env.events().since(player.getUUID(), 0);
        out.add("recentEvents", toJson(recent.subList(Math.max(0, recent.size() - 5), recent.size())));
        return out;
    }

    private static JsonArray dangers(ServerPlayer player, ServerLevel level, BlockPos at) {
        JsonArray dangers = new JsonArray();
        if (player.isOnFire()) dangers.add("on fire");
        if (player.isInLava()) dangers.add("in lava");
        if (player.getAirSupply() < player.getMaxAirSupply()) dangers.add("running out of air: " + 100 * Math.max(0, player.getAirSupply()) / player.getMaxAirSupply() + "% left");
        if (player.getHealth() <= 8) dangers.add("low health");
        if (player.getFoodData().getFoodLevel() <= 6) dangers.add("too hungry to sprint");
        BlockPos lava = findNearestBlock(player, 5, pos -> level.getFluidState(pos).is(FluidTags.LAVA));
        if (lava != null) dangers.add("lava at " + lava.toShortString());
        int drop = 0;
        BlockPos ahead = at.relative(player.getDirection());
        while (drop < 24 && level.getBlockState(ahead.below(drop)).getCollisionShape(level, ahead.below(drop)).isEmpty()
                && level.getFluidState(ahead.below(drop)).isEmpty()) {
            drop++;
        }
        if (drop > 4) dangers.add("a drop of " + (drop == 24 ? "24 or more" : drop - 1) + " blocks right ahead");
        return dangers;
    }

    /** The nearest of each kind, in the order a player would care about. */
    private static JsonObject usefulBlocks(ServerPlayer player, ServerLevel level) {
        Map<String, BlockPos> nearest = new TreeMap<>();
        for (BlockPos pos : BlockPos.withinManhattan(player.blockPosition(), 12, 6, 12)) {
            if (!level.isLoaded(pos)) continue;
            BlockState state = level.getBlockState(pos);
            if (state.is(Blocks.CRAFTING_TABLE) || state.is(Blocks.FURNACE) || state.is(Blocks.BLAST_FURNACE) || state.is(Blocks.SMOKER)
                    || state.is(BlockTags.BEDS) || level.getBlockEntity(pos) instanceof RandomizableContainerBlockEntity) {
                nearest.putIfAbsent(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(), pos.immutable());
            }
        }
        JsonObject out = new JsonObject();
        nearest.forEach((block, pos) -> out.addProperty(block, pos.toShortString()));
        return out;
    }

    private ToolCallResult toolCapturePov(JsonObject args) {
        JsonObject request = new JsonObject();
        request.addProperty("maxWidth", Math.max(128, Math.min(1280, optInt(args, "maxWidth", 768))));
        request.addProperty("marks", optBool(args, "marks", false));
        boolean outside = List.of("x", "y", "z", "side", "distance").stream().anyMatch(args::has);
        if (outside) {
            Vec3 place = new Vec3(reqDouble(args, "x"), reqDouble(args, "y"), reqDouble(args, "z"));
            Vec3 camera = cameraFor(place, optString(args, "side") == null ? "south_east" : optString(args, "side"), Math.max(3, Math.min(48, optDouble(args, "distance", 16))));
            runOnServer(() -> {
                requireOutsideView(requirePlayer(optString(args, "player")), place);
                return null;
            });
            addVec(request, "at", place);
            addVec(request, "from", camera);
        }
        var pending = askClient(optString(args, "player"), "capture", request);
        ClientLink.Reply reply = await(pending, 15);
        if (reply == null) return ToolCallResult.error("The player's client sent no picture within 15 seconds. The game window may be minimized.");
        if (reply.error() != null) return ToolCallResult.error(reply.error());
        if (reply.image() == null) return ToolCallResult.error("The player's client sent no picture.");
        if (outside && !"outside the player".equals(optString(reply.json(), "camera"))) {
            return ToolCallResult.error("The agy-terminal in the player's game is older than 3.1 and has no outside view. Tell them to update it, or stand where the build can be seen and leave out x, y and z.");
        }
        JsonObject out = runOnServer(() -> {
            ServerPlayer player = requirePlayer(optString(args, "player"));
            JsonObject about = new JsonObject();
            about.addProperty("player", player.getName().getString());
            about.addProperty("dimension", player.level().dimension().identifier().toString());
            addPos(about, player.blockPosition());
            about.addProperty("yaw", Math.round(player.getYRot() * 10.0) / 10.0);
            about.addProperty("pitch", Math.round(player.getXRot() * 10.0) / 10.0);
            about.addProperty("facing", player.getDirection().getName());
            JsonObject target = outside ? null : lookingAt(player);
            if (target != null) about.add("lookingAt", target);
            return about;
        });
        reply.json().entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
        return ToolCallResult.image(out, reply.image());
    }

    /** It sees what the player cannot see from where they stand, so not everybody may use it in survival. */
    private static void requireOutsideView(ServerPlayer player, Vec3 place) {
        if (!player.isCreative() && !player.isSpectator() && !player.createCommandSourceStack().permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
            throw new IllegalArgumentException("The view from outside is only for ops, creative and spectator mode. Without x, y and z this shows what the player sees.");
        }
        if (!place.closerThan(player.position(), MAX_VIEW_RANGE)) {
            throw new IllegalArgumentException("This place is more than " + MAX_VIEW_RANGE + " blocks from the player. Go closer first.");
        }
    }

    private static void addVec(JsonObject out, String name, Vec3 vec) {
        out.addProperty(name + "X", vec.x);
        out.addProperty(name + "Y", vec.y);
        out.addProperty(name + "Z", vec.z);
    }

    private ToolCallResult toolRecentEvents(JsonObject args) {
        UUID player = runOnServer(() -> requirePlayer(optString(args, "player")).getUUID());
        Set<String> types = Set.copyOf(optStrings(args, "types"));
        long since = args.has("since") && !args.get("since").isJsonNull() ? args.get("since").getAsLong() : 0;
        long deadline = System.currentTimeMillis() + (long) (waitSeconds(args, "waitSeconds", 0) * 1000);
        List<EventFeed.Event> events = List.of();
        try {
            for (long seen = since; ; ) {
                List<EventFeed.Event> news = env.events().await(player, seen, Math.max(0, deadline - System.currentTimeMillis()));
                events = news.stream().filter(e -> types.isEmpty() || types.contains(e.type())).toList();
                if (!events.isEmpty() || news.isEmpty()) break;
                seen = news.getLast().seq(); // only types nobody asked for: keep waiting
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        JsonObject out = new JsonObject();
        out.add("events", toJson(events));
        out.addProperty("lastSeq", events.isEmpty() ? since : events.getLast().seq());
        out.addProperty("terminalPush", env.notifier().isEnabled(player));
        return ToolCallResult.json(out);
    }

    private static JsonArray toJson(List<EventFeed.Event> events) {
        JsonArray list = new JsonArray();
        for (EventFeed.Event event : events) {
            JsonObject e = new JsonObject();
            e.addProperty("seq", event.seq());
            e.addProperty("secondsAgo", (System.currentTimeMillis() - event.timeMillis()) / 1000);
            e.addProperty("type", event.type());
            e.addProperty("text", event.text());
            list.add(e);
        }
        return list;
    }

    private ToolCallResult toolWatchEvents(JsonObject args) {
        if (!args.has("enabled")) return ToolCallResult.error("Missing required boolean parameter: enabled");
        ServerPlayer player = requirePlayer(optString(args, "player"));
        boolean on = optBool(args, "enabled", false);
        env.notifier().setEnabled(player.getUUID(), on);
        player.sendSystemMessage(Component.literal(on
                ? "[Agy] 自动模式已开启：游戏事件会发送到你的 agy 终端。/agy auto off 可关闭。"
                : "[Agy] 自动模式已关闭。").withStyle(ChatFormatting.YELLOW));
        JsonObject out = new JsonObject();
        out.addProperty("terminalPush", on);
        if (on) out.addProperty("note", "Events now arrive as lines starting with [Minecraft event]. They wait while the player is typing.");
        return ToolCallResult.json(out);
    }

    private static JsonObject lookingAt(ServerPlayer player) {
        BlockHitResult hit = lookFor(player, 64);
        if (hit.getType() != HitResult.Type.BLOCK) return null;
        JsonObject target = new JsonObject();
        addPos(target, hit.getBlockPos());
        target.addProperty("face", hit.getDirection().getName());
        target.addProperty("block", BlockStateParser.serialize(player.level().getBlockState(hit.getBlockPos())));
        return target;
    }

    private ToolCallResult toolPlayerInfo(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
        JsonObject out = new JsonObject();
        out.addProperty("name", player.getName().getString());
        out.addProperty("uuid", player.getStringUUID());
        out.addProperty("dimension", player.level().dimension().identifier().toString());
        out.addProperty("gamemode", player.gameMode().getName());

        JsonObject pos = new JsonObject();
        pos.addProperty("x", round(player.getX()));
        pos.addProperty("y", round(player.getY()));
        pos.addProperty("z", round(player.getZ()));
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

        JsonObject target = lookingAt(player);
        if (target != null) out.add("lookingAt", target);

        // Held item + non-empty inventory
        Inventory inv = player.getInventory();
        out.addProperty("selectedHotbarSlot", inv.getSelectedSlot());
        ItemStack held = inv.getSelectedItem();
        out.addProperty("heldItem", describe(held));

        JsonArray items = new JsonArray();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty()) {
                JsonObject item = new JsonObject();
                item.addProperty("slot", i);
                item.addProperty("id", itemId(stack));
                item.addProperty("count", stack.getCount());
                items.add(item);
            }
        }
        out.add("inventory", items);

        return ToolCallResult.json(out);
    }
}
