package com.agy.mc.mcp.tools;

import com.agy.mc.agent.ClientLink;
import com.agy.mc.game.ItemChoice;
import com.agy.mc.game.ResourceNames;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.agy.mc.network.TerminalPayloads;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class SurvivalTools extends ToolSet {
    private final NavigationTools navigation;

    public SurvivalTools(ToolEnv env, NavigationTools navigation) {
        super(env);
        this.navigation = navigation;
    }

    @Override
    public List<McpTool> tools() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool(
                "collect_resource",
                "Gather a resource by itself: finds the nearest matching blocks, walks there, digs them with the best tool and picks up the drops. Use this instead of many walk_to and mine_block calls. Takes any matching block in range, also from buildings.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "resource", prop("string", "What to get: a block or item name (e.g. wood, cobblestone, raw_iron, diamond, minecraft:oak_log) or a block tag (#minecraft:logs); several separated by commas"),
                        "count", prop("integer", "How many items to collect (default 16)"),
                        "radius", prop("integer", "Search radius without Baritone (default 32, max 48); Baritone searches all loaded chunks"),
                        "maxSeconds", prop("number", "How long to wait for the result (default and max " + MAX_WAIT_SECONDS + "). Baritone keeps going in the background after that.")
                ), List.of("resource")),
                this::toolCollectResource
        ));
        tools.add(new McpTool(
                "configure_reflexes",
                "Read or change the reflexes that the player's own client runs 20 times a second: eating, choosing tools, escaping lava, fire and drowning, and fighting back. Without arguments it only reports them.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "mode", prop("string", "auto (default): only while the AI is controlling the player; always: also during manual play; off"),
                        "autoEat", prop("boolean", "Eat when hungry or hurt (default true)"),
                        "autoTool", prop("boolean", "Switch to the best tool or weapon (default true)"),
                        "escapeHazards", prop("boolean", "Get out of lava, fire and deep water (default true)"),
                        "selfDefense", prop("boolean", "Hit back at hostile mobs in reach, and block with a shield (default true)")
                ), List.of()),
                this::toolConfigureReflexes
        ));
        tools.add(new McpTool(
                "mine_block",
                "Break one block at (x,y,z) at once (or the block the player is looking at), walking up to it first if needed. For gathering several blocks use collect_resource.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "x", prop("integer", "Optional block X (defaults to looking-at block)"),
                        "y", prop("integer", "Optional block Y"),
                        "z", prop("integer", "Optional block Z"),
                        "autoTool", prop("boolean", "Switch to the best tool in the inventory first (default true)"),
                        "autoWalk", prop("boolean", "Walk within reach first (default true)")
                ), List.of()),
                args -> toolMineBlockSmart(args)
        ));
        tools.add(new McpTool(
                "use_item",
                "Make the player right-click use their held item (in air, or on a block at x,y,z to open doors/chests, flip levers, place blocks, etc.).",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "x", prop("integer", "Optional target block X"),
                        "y", prop("integer", "Optional target block Y"),
                        "z", prop("integer", "Optional target block Z"),
                        "face", prop("string", "Block face: up (default), down, north, south, east, west"),
                        "offhand", prop("boolean", "Use offhand instead of main hand (default false)")
                ), List.of()),
                args -> runOnServer(() -> toolUseItem(args))
        ));
        tools.add(new McpTool(
                "interact_entity",
                "Turn toward and right-click interact with an entity (villager trade, feed animals, shear sheep, milk cow, tame, etc.).",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "uuid", prop("string", "Optional exact entity UUID"),
                        "entityType", prop("string", "Optional entity type (e.g. minecraft:villager, minecraft:sheep)"),
                        "maxRange", prop("number", "Max reach in blocks (default 6.0)"),
                        "offhand", prop("boolean", "Interact with offhand instead of main hand (default false)"),
                        "autoWalk", prop("boolean", "Walk within reach first (default true)")
                ), List.of()),
                args -> toolInteractEntitySmart(args)
        ));
        tools.add(new McpTool(
                "eat_food",
                "Automatically find edible food in the player's hotbar/inventory, equip it, and hold right-click until eaten.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "item", prop("string", "Optional preferred food item ID (e.g. minecraft:cooked_beef); omits to pick best nutrition food")
                ), List.of()),
                args -> toolEatFoodBlocking(args)
        ));
        return tools;
    }

    private ToolCallResult toolCollectResource(JsonObject args) {
        List<String> names = optStrings(args, "resource");
        if (names.isEmpty()) return ToolCallResult.error("Missing required string parameter: resource");
        return collect(navigation.playerName(args), names, Math.max(1, Math.min(2304, optInt(args, "count", 16))),
                Math.max(4, Math.min(48, optInt(args, "radius", 32))), Math.max(5, waitSeconds(args, "maxSeconds", MAX_WAIT_SECONDS)));
    }

    /** @param count how many items to get, or 0 to go on until stopped (Baritone only) */
    ToolCallResult collect(String player, List<String> names, int count, int radius, double maxSeconds) {
        List<Block> blocks = runOnServer(() -> {
            List<Block> wanted = ResourceNames.blocksFor(names);
            Inventory inv = requirePlayer(player).getInventory();
            List<Block> possible = wanted.stream().filter(b -> ItemChoice.canHarvest(inv, b.defaultBlockState())).toList();
            if (possible.isEmpty()) {
                throw new IllegalArgumentException("No tool in the inventory can harvest " + BuiltInRegistries.BLOCK.getKey(wanted.getFirst())
                        + ", so it would drop nothing. Craft a better one first.");
            }
            return possible;
        });
        int turn = navigation.takeTurn(player);
        Map<String, Integer> before = runOnServer(() -> countItems(requirePlayer(player)));

        JsonObject task = new JsonObject();
        JsonArray ids = new JsonArray();
        blocks.forEach(b -> ids.add(BuiltInRegistries.BLOCK.getKey(b).toString()));
        task.add("blocks", ids);
        task.addProperty("count", count);
        JsonObject out = runTask(player, "mine", task, maxSeconds);
        boolean baritone = out != null;
        if (!baritone) {
            out = gather(player, blocks, count == 0 ? Integer.MAX_VALUE : count, radius, maxSeconds, turn, before);
        } else if (out.get("status").getAsString().equals("running")) {
            out.addProperty("hint", "Baritone is still at it. Its end shows up in get_recent_events; baritone_cancel stops it.");
        }
        out.addProperty("engine", baritone ? "baritone" : "built-in");
        Map<String, Integer> gained = runOnServer(() -> countItems(requirePlayer(player)));
        before.forEach((item, had) -> gained.computeIfPresent(item, (k, has) -> has - had));
        gained.values().removeIf(n -> n <= 0);
        out.add("collected", toJson(gained));
        return ToolCallResult.json(out);
    }

    /** Collects without Baritone, from what can be reached on foot. */
    private JsonObject gather(String player, List<Block> blocks, int count, int radius, double maxSeconds, int turn,
                              Map<String, Integer> before) {
        long deadline = System.currentTimeMillis() + (long) (maxSeconds * 1000);
        Set<BlockPos> unreachable = new HashSet<>();
        Set<Item> drops = new HashSet<>();
        blocks.forEach(b -> drops.add(b.asItem()));
        int mined = 0;
        String reason;
        while (true) {
            if (!navigation.hasTurn(player, turn)) {
                reason = "cancelled";
                break;
            }
            if (runOnServer(() -> gained(requirePlayer(player), drops, before)) >= count) {
                reason = "collected";
                break;
            }
            double left = (deadline - System.currentTimeMillis()) / 1000.0;
            if (left < 1) {
                reason = "timeout";
                break;
            }
            BlockPos target = runOnServer(() -> {
                ServerPlayer p = requirePlayer(player);
                return findNearestBlock(p, radius, pos -> blocks.contains(p.level().getBlockState(pos).getBlock())
                        && !unreachable.contains(pos) && isExposed(p.level(), pos));
            });
            if (target == null) {
                reason = unreachable.isEmpty() ? "none_found_in_range" : "rest_is_unreachable";
                break;
            }
            if (!inReach(player, target)) {
                navigation.walk(player, NavigationTools.WalkPlan.near(target.getX() + 0.5, target.getY(), target.getZ() + 0.5, 2.8, Math.min(15, left)), turn);
            }
            if (!inReach(player, target)) {
                unreachable.add(target);
                continue;
            }
            runOnServer(() -> {
                ServerPlayer p = requirePlayer(player);
                BlockState state = p.level().getBlockState(target);
                ItemStack tool = p.getInventory().getItem(ItemChoice.toolFor(p.getInventory(), state));
                Block.getDrops(state, p.level(), target, null, p, tool).forEach(drop -> drops.add(drop.getItem()));
                return null;
            });
            if (dig(player, target)) {
                mined++;
                pickUp(player, target, drops, turn);
            } else {
                unreachable.add(target);
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("status", "finished");
        out.addProperty("reason", reason);
        out.addProperty("blocksMined", mined);
        if (reason.equals("timeout")) {
            out.addProperty("hint", "Call collect_resource again to go on.");
        }
        return out;
    }

    private boolean inReach(String player, BlockPos pos) {
        return runOnServer(() -> requirePlayer(player).isWithinBlockInteractionRange(pos, 0));
    }

    private static int gained(ServerPlayer player, Set<Item> items, Map<String, Integer> before) {
        Map<String, Integer> now = countItems(player);
        return items.stream().map(item -> BuiltInRegistries.ITEM.getKey(item).toString())
                .mapToInt(id -> now.getOrDefault(id, 0) - before.getOrDefault(id, 0)).sum();
    }

    private static boolean isExposed(ServerLevel level, BlockPos pos) {
        for (Direction side : Direction.values()) {
            BlockPos next = pos.relative(side);
            if (level.isLoaded(next) && level.getBlockState(next).getCollisionShape(level, next).isEmpty()) return true;
        }
        return false;
    }

    /** Digs the block like a player would. Older clients cannot, so for them the server breaks it. */
    private boolean dig(String player, BlockPos pos) {
        JsonObject args = new JsonObject();
        addPos(args, pos);
        var pending = askClient(player, "dig", args);
        if (pending == null) {
            args.addProperty("player", player);
            return !runOnServer(() -> toolMineBlock(args)).isError();
        }
        ClientLink.Reply reply = await(pending, 30);
        return reply != null && reply.error() == null && reply.json().get("broken").getAsBoolean();
    }

    private void pickUp(String player, BlockPos from, Set<Item> drops, int turn) {
        for (int tries = 0; tries < 3 && navigation.hasTurn(player, turn); tries++) {
            if (!sleep(tries == 0 ? 600 : 150)) return; // a fresh drop cannot be picked up for half a second
            Vec3 item = runOnServer(() -> {
                ServerPlayer p = requirePlayer(player);
                return p.level().getEntitiesOfClass(ItemEntity.class, new AABB(from).inflate(6), e -> e.isAlive() && drops.contains(e.getItem().getItem()))
                        .stream().min(Comparator.comparingDouble(e -> e.distanceToSqr(p))).map(Entity::position).orElse(null);
            });
            if (item == null) return;
            navigation.walk(player, NavigationTools.WalkPlan.near(item.x, item.y, item.z, 0.7, 5), turn);
        }
    }

    private ToolCallResult toolConfigureReflexes(JsonObject args) {
        var pending = askClient(optString(args, "player"), "reflex", args);
        if (pending == null) return ToolCallResult.error("Player client needs agy-terminal v2.0.0+ for reflexes.");
        ClientLink.Reply reply = await(pending, 10);
        if (reply == null) return ToolCallResult.error("The player's client did not answer.");
        return reply.error() != null ? ToolCallResult.error(reply.error()) : ToolCallResult.json(reply.json());
    }

    private ToolCallResult toolMineBlockSmart(JsonObject args) {
        if (optBool(args, "autoWalk", true) && args.has("x") && args.has("y") && args.has("z")) {
            navigation.approachBlock(navigation.playerName(args), new BlockPos(reqInt(args, "x"), reqInt(args, "y"), reqInt(args, "z")), 48, 15);
        }
        return runOnServer(() -> toolMineBlock(args));
    }

    private ToolCallResult toolMineBlock(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));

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
        if (optBool(args, "autoTool", true)) {
            int slot = ItemChoice.toolFor(player.getInventory(), prev);
            if (slot != player.getInventory().getSelectedSlot()) equip(player, slot);
        }
        player.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(pos));
        player.swing(InteractionHand.MAIN_HAND);
        boolean destroyed = player.gameMode.destroyBlock(pos);

        JsonObject out = new JsonObject();
        out.addProperty("destroyed", destroyed);
        out.addProperty("block", BlockStateParser.serialize(prev));
        addPos(out, pos);
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolUseItem(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));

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
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolInteractEntitySmart(JsonObject args) {
        if (optBool(args, "autoWalk", true)) {
            navigation.approachEntity(args, 3.8);
        }
        return runOnServer(() -> toolInteractEntity(args));
    }

    private ToolCallResult toolInteractEntity(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));

        double maxRange = Math.max(1.0, Math.min(16.0, optDouble(args, "maxRange", 6.0)));
        List<Entity> found = findEntities(player, maxRange, args, e -> true);

        if (found.isEmpty()) {
            return ToolCallResult.error("No matching entity found within " + maxRange + " blocks.");
        }
        Entity target = found.getFirst();

        InteractionHand hand = optBool(args, "offhand", false) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        player.lookAt(EntityAnchorArgument.Anchor.EYES, target.getEyePosition());
        InteractionResult res = player.interactOn(target, hand, target.position());
        player.swing(hand);

        JsonObject out = new JsonObject();
        out.addProperty("interactedWith", target.getName().getString());
        out.addProperty("type", typeId(target));
        out.addProperty("uuid", target.getStringUUID());
        out.addProperty("result", res.toString());
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolEatFoodBlocking(JsonObject args) {
        String playerName = optString(args, "player");
        NavigationTools.PosSnap before = navigation.readPlayerPos(playerName);
        ToolCallResult res = runOnServer(() -> toolEatFood(args));
        if (res.isError()) return res;

        long endMs = System.currentTimeMillis() + 2100L;
        NavigationTools.PosSnap after = before;
        while (System.currentTimeMillis() < endMs) {
            if (!sleep(200)) break;
            after = navigation.readPlayerPos(playerName);
            if (!after.online() || after.foodLevel() > before.foodLevel()) {
                break;
            }
        }
        JsonObject out = com.google.gson.JsonParser.parseString(res.text()).getAsJsonObject();
        out.addProperty("status", after.foodLevel() > before.foodLevel() ? "ate_successfully" : "finished");
        out.addProperty("foodLevelBefore", before.foodLevel());
        out.addProperty("foodLevelAfter", after.foodLevel());
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolEatFood(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
        Inventory inv = player.getInventory();
        String preferred = optString(args, "item");
        int slot = -1;
        if (preferred == null || preferred.isBlank()) {
            slot = ItemChoice.food(inv);
        } else {
            for (int i = 0; i < ItemChoice.SLOTS && slot < 0; i++) {
                ItemStack stack = inv.getItem(i);
                if (stack.has(DataComponents.FOOD) && itemId(stack).equals(withNamespace(preferred))) slot = i;
            }
        }
        if (slot < 0) {
            return ToolCallResult.error("No edible food found in player inventory. Risky or precious food is eaten only when named with 'item'.");
        }
        equip(player, slot);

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
        out.addProperty("food", itemId(chosen));
        out.addProperty("nutrition", chosen.get(DataComponents.FOOD).nutrition());
        out.addProperty("currentFoodLevel", player.getFoodData().getFoodLevel());
        return ToolCallResult.json(out);
    }
}
