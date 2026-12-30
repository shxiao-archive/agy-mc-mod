package com.agy.mc.mcp.tools;

import com.agy.mc.agent.ClientLink;
import com.agy.mc.game.ItemChoice;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.agy.mc.network.TerminalPayloads;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class CombatTools extends ToolSet {
    private final NavigationTools navigation;

    public CombatTools(ToolEnv env, NavigationTools navigation) {
        super(env);
        this.navigation = navigation;
    }

    @Override
    public List<McpTool> tools() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool(
                "engage_combat",
                "Fight one or more mobs until they are dead: walks up, picks the best weapon, aims, times each hit with the cooldown, strafes, blocks with a shield, backs off from creepers and retreats on low health. Use this instead of many attack_entity calls. Without uuid or entityType it takes the nearest hostile mob; it attacks a player only when you give that player's uuid.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "uuid", prop("string", "Optional exact entity UUID"),
                        "entityType", prop("string", "Optional entity type (e.g. minecraft:zombie, minecraft:cow)"),
                        "maxRange", prop("number", "How far away targets may be (default 16, max 48)"),
                        "kills", prop("integer", "How many to defeat one after another (default 1, max 20)"),
                        "retreatHealth", prop("number", "Back off and stop at this health; 20 is full (default 6)"),
                        "maxSeconds", prop("number", "Time limit in seconds (default 30, max " + MAX_WAIT_SECONDS + ")")
                ), List.of()),
                this::toolEngageCombat
        ));
        tools.add(new McpTool(
                "attack_entity",
                "Hit an entity once, by UUID, entity type (e.g. minecraft:zombie), or the nearest living entity within range. To fight something until it is dead use engage_combat.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "uuid", prop("string", "Optional exact entity UUID"),
                        "entityType", prop("string", "Optional entity type filter (e.g. minecraft:zombie)"),
                        "maxRange", prop("number", "Search reach in blocks (default 6.0, max 16.0)"),
                        "autoTool", prop("boolean", "Switch to the best weapon first (default true)"),
                        "autoWalk", prop("boolean", "Walk within reach first (default true)")
                ), List.of()),
                args -> toolAttackEntitySmart(args)
        ));
        tools.add(new McpTool(
                "player_action",
                "Low level: hold or repeat one key (Carpet ActionPack style). Prefer engage_combat, collect_resource, mine_block or eat_food where they fit. Modes: run attack, use, jump, sneak, or sprint in 'once', 'continuous', 'interval' (every N ticks), or 'stop' mode.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "action", prop("string", "Action name: attack, use, jump, sneak, sprint, or all (for stop)"),
                        "trigger", prop("string", "Trigger mode: once, continuous, interval, or stop"),
                        "intervalTicks", prop("integer", "Ticks between triggers when trigger='interval' (e.g. 12 for sword cooldown, default 12)"),
                        "durationTicks", prop("integer", "Optional auto-stop duration in ticks (20 ticks = 1s; omit or 0 for continuous until stopped)")
                ), List.of("action", "trigger")),
                args -> runOnServer(() -> toolPlayerAction(args))
        ));
        return tools;
    }

    private ToolCallResult toolAttackEntitySmart(JsonObject args) {
        if (optBool(args, "autoWalk", true)) {
            navigation.approachEntity(args, 3.8);
        }
        return runOnServer(() -> toolAttackEntity(args));
    }

    private ToolCallResult toolEngageCombat(JsonObject args) {
        String player = navigation.playerName(args);
        double range = Math.max(4, Math.min(48, optDouble(args, "maxRange", 16)));
        int kills = Math.max(1, Math.min(20, optInt(args, "kills", 1)));
        double retreatHealth = Math.max(0, Math.min(20, optDouble(args, "retreatHealth", 6)));
        long deadline = System.currentTimeMillis() + (long) (Math.max(3, waitSeconds(args, "maxSeconds", 30)) * 1000);
        if (!runOnServer(() -> ClientLink.supports(requirePlayer(player)))) {
            return ToolCallResult.error("Player client needs agy-terminal v2.0.0+ for engage_combat. Use attack_entity instead.");
        }
        int turn = navigation.takeTurn(player);

        JsonArray defeated = new JsonArray();
        String reason = null;
        String lastTarget = null;
        int detours = 0;
        while (reason == null) {
            double left = (deadline - System.currentTimeMillis()) / 1000.0;
            Entity target = left < 1 ? null : runOnServer(() -> findTarget(requirePlayer(player), range, args));
            if (left < 1) {
                reason = "timeout";
            } else if (!navigation.hasTurn(player, turn)) {
                reason = "cancelled";
            } else if (target == null) {
                if (lastTarget == null) {
                    return ToolCallResult.error("No matching target within " + range + " blocks.");
                }
                reason = "no_more_targets";
            } else {
                lastTarget = describe(target);
                double distance = distance(player, target);
                if (distance > 6) {
                    // In short legs, because the target moves too.
                    navigation.walk(player, NavigationTools.WalkPlan.near(target.getX(), target.getY(), target.getZ(), 3, Math.min(3, left)), turn);
                    double now = distance(player, target);
                    if (now > 8) {
                        if (now > distance - 2 && ++detours > 3) reason = "cannot_reach_target";
                        continue;
                    }
                }
                JsonObject fight = new JsonObject();
                fight.addProperty("entityId", target.getId());
                fight.addProperty("retreatHealth", retreatHealth);
                fight.addProperty("maxTicks", (int) (Math.max(1, (deadline - System.currentTimeMillis()) / 1000.0) * 20));
                JsonObject result = runTask(player, "combat", fight, Math.max(1, (deadline - System.currentTimeMillis()) / 1000.0) + 2);
                String end = result == null || !result.has("reason") ? "timeout" : result.get("reason").getAsString();
                if (runOnServer(() -> !target.isAlive())) {
                    defeated.add(lastTarget);
                    detours = 0;
                    if (defeated.size() >= kills) reason = "defeated";
                } else if (end.equals("stuck")) {
                    if (++detours > 3) reason = "cannot_reach_target";
                } else if (!end.equals("target_gone")) {
                    reason = end;
                }
            }
        }

        JsonObject out = new JsonObject();
        out.addProperty("reason", reason);
        out.add("defeated", defeated);
        if (defeated.size() < kills) out.addProperty("lastTarget", lastTarget);
        runOnServer(() -> {
            ServerPlayer p = requirePlayer(player);
            out.addProperty("health", round(p.getHealth()));
            out.addProperty("foodLevel", p.getFoodData().getFoodLevel());
            return null;
        });
        return ToolCallResult.json(out);
    }

    private double distance(String player, Entity target) {
        return navigation.readPlayerPos(player).distanceTo(target.getX(), target.getY(), target.getZ());
    }

    /** Other players are a target only by uuid, and tamed animals are never picked by accident. */
    private static Entity findTarget(ServerPlayer player, double range, JsonObject args) {
        boolean byUuid = optString(args, "uuid") != null && !optString(args, "uuid").isBlank();
        return findEntities(player, range, args, e -> e instanceof Enemy).stream()
                .filter(e -> e instanceof LivingEntity && (byUuid || !(e instanceof Player) && !(e instanceof OwnableEntity pet && pet.getOwnerReference() != null)))
                .findFirst().orElse(null);
    }

    private static String describe(Entity entity) {
        return typeId(entity) + (entity.hasCustomName() ? " \"" + entity.getName().getString() + "\"" : "");
    }

    private ToolCallResult toolAttackEntity(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));

        double maxRange = Math.max(1.0, Math.min(16.0, optDouble(args, "maxRange", 6.0)));
        List<Entity> candidates = findEntities(player, maxRange, args, e -> e instanceof LivingEntity);

        if (candidates.isEmpty()) {
            return ToolCallResult.error("No matching entity found within " + maxRange + " blocks.");
        }
        Entity target = candidates.getFirst();
        if (optBool(args, "autoTool", true)) {
            int slot = ItemChoice.weapon(player.getInventory());
            if (slot != player.getInventory().getSelectedSlot()) equip(player, slot);
        }

        player.lookAt(EntityAnchorArgument.Anchor.EYES, target.getEyePosition());
        player.swing(InteractionHand.MAIN_HAND);
        player.attack(target);

        JsonObject out = new JsonObject();
        out.addProperty("attacked", target.getName().getString());
        out.addProperty("type", typeId(target));
        out.addProperty("uuid", target.getStringUUID());
        if (target instanceof LivingEntity living) {
            out.addProperty("remainingHealth", living.getHealth());
        }
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolPlayerAction(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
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
        return ToolCallResult.json(out);
    }
}
