package com.agy.mc.mcp.tools;

import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.google.gson.JsonObject;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Right-clicking things. */
public final class InteractionTools extends ToolSet {
    private final NavigationTools navigation;

    public InteractionTools(ToolEnv env, NavigationTools navigation) {
        super(env);
        this.navigation = navigation;
    }

    @Override
    public List<McpTool> tools() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool(
                "use_item",
                "Make the player right-click use their held item (in air, or on a block at x,y,z to open doors/chests, flip levers, place blocks, etc.). With holdTicks the button stays down, as needed to eat, drink, draw a bow or raise a shield.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "x", prop("integer", "Optional target block X"),
                        "y", prop("integer", "Optional target block Y"),
                        "z", prop("integer", "Optional target block Z"),
                        "face", prop("string", "Block face: up (default), down, north, south, east, west"),
                        "offhand", prop("boolean", "Use offhand instead of main hand (default false)"),
                        "holdTicks", prop("integer", "Keep the button down for this long instead of clicking (eating takes 40 ticks, a full bow shot 25; max 200). With x, y and z the player looks there first.")
                ), List.of()),
                args -> optInt(args, "holdTicks", 0) > 0 ? holdItem(args) : runOnServer(() -> toolUseItem(args))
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
        return tools;
    }

    private ToolCallResult holdItem(JsonObject args) {
        String player = playerName(args);
        int ticks = Math.min(200, optInt(args, "holdTicks", 0));
        if (args.has("x") && args.has("y") && args.has("z")) {
            Vec3 at = new Vec3(reqInt(args, "x") + 0.5, reqInt(args, "y") + 0.5, reqInt(args, "z") + 0.5);
            runOnServer(() -> {
                requirePlayer(player).lookAt(EntityAnchorArgument.Anchor.EYES, at);
                return null;
            });
        }
        JsonObject keys = new JsonObject();
        keys.addProperty("use", true);
        keys.addProperty("ticks", ticks);
        String before = runOnServer(() -> describe(requirePlayer(player).getMainHandItem()));
        JsonObject out = runTask(player, "hold", keys, 60, ticks / 20.0 + 3, "use_item");
        return runOnServer(() -> {
            ServerPlayer p = requirePlayer(player);
            out.addProperty("heldBefore", before);
            out.addProperty("heldAfter", describe(p.getMainHandItem()));
            out.addProperty("foodLevel", p.getFoodData().getFoodLevel());
            return ToolCallResult.json(out);
        });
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
            String player = playerName(args);
            double maxRange = Math.max(4.0, Math.min(24.0, optDouble(args, "maxRange", 12.0)));
            Vec3 target = runOnServer(() -> findEntities(requirePlayer(player), maxRange, args, e -> e instanceof LivingEntity)
                    .stream().findFirst().map(Entity::position).orElse(null));
            if (target != null) navigation.approach(player, target, 3.8, 2);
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
}
