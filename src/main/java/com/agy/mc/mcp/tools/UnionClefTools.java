package com.agy.mc.mcp.tools;

import com.agy.mc.agent.ClientLink;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.google.gson.JsonObject;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Whole jobs that the UnionClef mod in the player's game carries out. */
public final class UnionClefTools extends ToolSet {
    public UnionClefTools(ToolEnv env) {
        super(env);
    }

    @Override
    public List<McpTool> tools() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool(
                "unionclef_command",
                "Let UnionClef do a whole job in the player's game. It finds, mines, crafts, smelts, fights and eats by itself, digging and building blocks on its way, so mind buildings nearby. "
                        + "Use it for everything that takes more than one step: '@get oak_log 16', '@get iron_pickaxe' (makes everything needed for it), '@get [iron_ingot 8, torch 16]', "
                        + "'@goto x y z', '@goto x z', '@food 20', '@equip iron', '@deposit' (all but tools into chests), '@give player item 5', '@follow player', '@hero' (hunts hostile mobs until stopped). "
                        + "The count of @get is on top of what the player already has. '@list' and '@help' show the rest; ';' joins commands. "
                        + "A job that outlasts the wait goes on by itself: unionclef_status shows its progress, get_recent_events its end, stop_player_control ends it. A new job replaces the old one.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "command", prop("string", "The UnionClef command"),
                        "waitSeconds", prop("number", "How long to wait for the end (default and max " + MAX_WAIT_SECONDS + ")"),
                        "maxSeconds", prop("number", "Stop the job after this time (default 600, max 3600)")
                ), List.of("command")),
                this::toolCommand
        ));
        tools.add(new McpTool(
                "unionclef_status",
                "What UnionClef is doing right now in the player's game: the job, its tree of steps, whether it is fighting or eating, and its last messages.",
                schema(Map.of("player", prop("string", PLAYER_DESC)), List.of()),
                this::toolStatus
        ));
        tools.add(new McpTool(
                "mine_block",
                "Break exactly one block at (x,y,z), or the block the player is looking at: walks up to it, takes the best tool and digs. For gathering use unionclef_command '@get'.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "x", prop("integer", "Optional block X (defaults to looking-at block)"),
                        "y", prop("integer", "Optional block Y"),
                        "z", prop("integer", "Optional block Z")
                ), List.of()),
                this::toolMineBlock
        ));
        tools.add(new McpTool(
                "attack_entity",
                "Fight one mob until it is dead: goes there, takes the best weapon and hits. Without uuid or entityType it takes the nearest hostile mob. The player already defends themselves without this.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "uuid", prop("string", "Exact entity UUID. The only way to target another player."),
                        "entityType", prop("string", "Nearest of this type (e.g. minecraft:zombie). Never picks tamed animals."),
                        "maxRange", prop("number", "Search radius in blocks (default 16, max 48)"),
                        "maxSeconds", prop("number", "Give up after this time (default 30, max " + MAX_WAIT_SECONDS + ")")
                ), List.of()),
                this::toolAttackEntity
        ));
        return tools;
    }

    private ToolCallResult toolCommand(JsonObject args) {
        String line = reqString(args, "command").trim().replaceFirst("^@", "");
        if (line.isEmpty()) return ToolCallResult.error("Command cannot be empty.");
        String player = playerName(args);
        JsonObject task = new JsonObject();
        task.addProperty("command", line);

        Map<String, Integer> before = runOnServer(() -> countItems(requirePlayer(player)));
        JsonObject out = runTask(player, "command", task, Math.max(5, Math.min(3600, optDouble(args, "maxSeconds", 600))),
                waitSeconds(args, "waitSeconds", MAX_WAIT_SECONDS), "unionclef_command '@" + line + "'");
        Map<String, Integer> after = runOnServer(() -> countItems(requirePlayer(player)));
        addDifference(out, "gained", before, after);
        addDifference(out, "lost", after, before);
        addPosition(out, player);
        if (out.get("status").getAsString().equals("running")) {
            ClientLink.Reply status = await(askClient(player, "status", new JsonObject()), 3);
            if (status != null && status.error() == null) out.add("unionclef", status.json().get("unionclef"));
        }
        return "error".equals(optString(out, "reason")) ? ToolCallResult.errorJson(out) : ToolCallResult.json(out);
    }

    private static void addDifference(JsonObject out, String name, Map<String, Integer> from, Map<String, Integer> to) {
        Map<String, Integer> more = new TreeMap<>();
        to.forEach((item, count) -> {
            int extra = count - from.getOrDefault(item, 0);
            if (extra > 0) more.put(item, extra);
        });
        if (!more.isEmpty()) out.add(name, toJson(more));
    }

    private ToolCallResult toolStatus(JsonObject args) {
        ClientLink.Reply reply = await(askClient(optString(args, "player"), "status", new JsonObject()), 10);
        if (reply == null) return ToolCallResult.error("The player's client did not answer.");
        if (reply.error() != null) return ToolCallResult.error(reply.error());
        return reply.json().get("unionclef").isJsonObject() ? ToolCallResult.json(reply.json()) : ToolCallResult.error(UNIONCLEF_HINT);
    }

    private ToolCallResult toolMineBlock(JsonObject args) {
        String player = playerName(args);
        record Target(BlockPos pos, BlockState state) {}
        Target target = runOnServer(() -> {
            ServerPlayer p = requirePlayer(player);
            BlockPos pos = args.has("x") && args.has("y") && args.has("z")
                    ? new BlockPos(reqInt(args, "x"), reqInt(args, "y"), reqInt(args, "z")) : blockInSight(p, 8);
            if (pos == null) throw new IllegalArgumentException("Player is not looking at any block within 8 blocks.");
            if (!pos.closerToCenterThan(p.position(), 64)) throw new IllegalArgumentException("The block is more than 64 blocks away. Use walk_to first.");
            BlockState state = p.level().getBlockState(pos);
            if (state.isAir()) throw new IllegalArgumentException("Target position is already air.");
            return new Target(pos, state);
        });
        JsonObject task = new JsonObject();
        addPos(task, target.pos());
        JsonObject out = runTask(player, "break", task, 30, 33, "mine_block");
        sleep(250); // the server may finish the block a few ticks after the client
        out.addProperty("destroyed", runOnServer(() -> !requirePlayer(player).level().getBlockState(target.pos()).is(target.state().getBlock())));
        out.addProperty("block", BlockStateParser.serialize(target.state()));
        addPos(out, target.pos());
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolAttackEntity(JsonObject args) {
        String player = playerName(args);
        double range = Math.max(1, Math.min(48, optDouble(args, "maxRange", 16)));
        double maxSeconds = Math.max(3, waitSeconds(args, "maxSeconds", 30));
        Entity target = runOnServer(() -> findTarget(requirePlayer(player), range, args));
        if (target == null) return ToolCallResult.error("No matching target within " + range + " blocks.");

        JsonObject task = new JsonObject();
        task.addProperty("entityId", target.getId());
        JsonObject out = runTask(player, "attack", task, maxSeconds, maxSeconds + 3, "attack_entity");
        return runOnServer(() -> {
            ServerPlayer p = requirePlayer(player);
            out.addProperty("target", BuiltInRegistries.ENTITY_TYPE.getKey(target.getType()) + (target.hasCustomName() ? " \"" + target.getName().getString() + "\"" : ""));
            out.addProperty("defeated", !target.isAlive());
            if (target.isAlive() && target instanceof LivingEntity living) out.addProperty("targetHealth", round(living.getHealth()));
            out.addProperty("health", round(p.getHealth()));
            return ToolCallResult.json(out);
        });
    }

    /** Other players are a target only by uuid, and tamed animals are never picked by accident. */
    private static Entity findTarget(ServerPlayer player, double range, JsonObject args) {
        boolean byUuid = optString(args, "uuid") != null && !optString(args, "uuid").isBlank();
        return findEntities(player, range, args, e -> e instanceof Enemy).stream()
                .filter(e -> e instanceof LivingEntity && (byUuid || !(e instanceof Player) && !(e instanceof OwnableEntity pet && pet.getOwnerReference() != null)))
                .findFirst().orElse(null);
    }
}
