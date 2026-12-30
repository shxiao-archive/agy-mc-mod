package com.agy.mc.mcp.tools;

import com.agy.mc.agent.ClientLink;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ServerPathfinder;
import com.agy.mc.mcp.ToolCallResult;
import com.agy.mc.network.TerminalPayloads;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Moving the player around. The other tools use it to get within reach of something. */
public final class NavigationTools extends ToolSet {
    /** Counts who last started to move a player. A walk that finds a newer number gives way. */
    private final Map<String, Integer> turns = new ConcurrentHashMap<>();

    public NavigationTools(ToolEnv env) {
        super(env);
    }

    @Override
    public List<McpTool> tools() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool(
                "walk_to",
                "Walk the player to (x, y, z) and wait until they arrive. This is the default way to get anywhere: it plans a route around walls, water, lava and drops, climbs ladders, opens doors and plans again when blocked. Uses Baritone when the player's client has it.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "x", prop("number", "Destination X"),
                        "y", prop("number", "Destination Y (optional; defaults to the ground at x/z)"),
                        "z", prop("number", "Destination Z"),
                        "sprint", prop("boolean", "Sprint on open stretches (default true)"),
                        "sneak", prop("boolean", "Sneak while walking (default false)"),
                        "maxSeconds", prop("number", "Maximum travel duration in seconds (default 20, max " + MAX_WAIT_SECONDS + ")"),
                        "tolerance", prop("number", "Arrival distance in blocks (default 1.5)"),
                        "waitForArrival", prop("boolean", "Wait until the player arrives or gets blocked and return final position (default true)"),
                        "allowTerrainEdits", prop("boolean", "Let Baritone dig through and bridge with blocks where there is no open route (default false, so buildings stay intact)")
                ), List.of("x", "z")),
                this::toolWalkTo
        ));
        tools.add(new McpTool(
                "move_player",
                "Low level: directly hold the player character's movement keys (forward/backward/left/right/jump/sneak/sprint) for a duration in ticks (20 ticks = 1 second). Prefer walk_to for getting somewhere.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "forward", prop("boolean", "Hold W / forward"),
                        "backward", prop("boolean", "Hold S / backward"),
                        "left", prop("boolean", "Hold A / strafe left"),
                        "right", prop("boolean", "Hold D / strafe right"),
                        "jump", prop("boolean", "Hold Space / jump"),
                        "sneak", prop("boolean", "Hold Shift / sneak"),
                        "sprint", prop("boolean", "Hold Sprint"),
                        "durationTicks", prop("integer", "How many ticks to hold (20 ticks = 1s, default 20, max 600)"),
                        "waitForCompletion", prop("boolean", "Wait until movement finishes and return final coordinates (default true for <= 10s)")
                ), List.of()),
                args -> toolMovePlayerBlocking(args)
        ));
        tools.add(new McpTool(
                "follow_entity",
                "Keep following a player or entity (by targetPlayer, uuid, or entityType) in the background until the time is up or stop_player_control. Uses Baritone when the player's client has it.",
                schema(Map.of(
                        "player", prop("string", "Player who will follow (defaults to the player who owns this terminal)"),
                        "targetPlayer", prop("string", "Name of another player to follow"),
                        "uuid", prop("string", "Entity UUID to follow"),
                        "entityType", prop("string", "Nearest entity type to follow (e.g. minecraft:wolf, minecraft:villager)"),
                        "distance", prop("number", "Follow stop distance in blocks (default 2.5)"),
                        "sprint", prop("boolean", "Sprint when far behind (default true)"),
                        "durationSeconds", prop("number", "Max follow duration in seconds (default 60, max 600)")
                ), List.of()),
                this::toolFollowEntity
        ));
        tools.add(new McpTool(
                "stop_player_control",
                "Immediately stop everything the AI makes the player do (walking, following, mining, fighting, Baritone) and release all keys.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC)
                ), List.of()),
                args -> runOnServer(() -> toolStopPlayerControl(args))
        ));
        tools.add(new McpTool(
                "look_at",
                "Turn the player character's head/camera to look at a coordinate (x,y,z) or in an explicit direction (yaw, pitch).",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "x", prop("number", "Target look-at X"),
                        "y", prop("number", "Target look-at Y"),
                        "z", prop("number", "Target look-at Z"),
                        "yaw", prop("number", "Explicit yaw angle (alternative to x/y/z)"),
                        "pitch", prop("number", "Explicit pitch angle -90..90 (alternative to x/y/z)")
                ), List.of()),
                args -> runOnServer(() -> toolLookAt(args))
        ));
        tools.add(new McpTool(
                "teleport_player",
                "Teleport a player to target coordinates (and optional dimension/rotation).",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "x", prop("number", "Target X"),
                        "y", prop("number", "Target Y"),
                        "z", prop("number", "Target Z"),
                        "dimension", prop("string", "Optional target dimension ID"),
                        "yaw", prop("number", "Optional yaw rotation"),
                        "pitch", prop("number", "Optional pitch rotation")
                ), List.of("x", "y", "z")),
                args -> runOnServer(() -> toolTeleportPlayer(args))
        ));
        tools.add(new McpTool(
                "mount_entity",
                "Mount/ride a nearby vehicle or ridable mob (boat, minecart, horse, camel, donkey, pig, strider).",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "uuid", prop("string", "Optional exact entity UUID"),
                        "entityType", prop("string", "Optional entity type filter (e.g. minecraft:oak_boat, minecraft:minecart, minecraft:horse)"),
                        "maxRange", prop("number", "Search radius in blocks (default 6.0)")
                ), List.of()),
                args -> runOnServer(() -> toolMountEntity(args))
        ));
        tools.add(new McpTool(
                "dismount",
                "Make the player dismount from their current vehicle or mount.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC)
                ), List.of()),
                args -> runOnServer(() -> toolDismount(args))
        ));
        return tools;
    }

    private record WalkDispatch(double tx, double ty, double tz, int waypoints, boolean pathReachedGoal, boolean usesPathfinder) {}

    record PosSnap(boolean online, double x, double y, double z, int foodLevel) {
        double distanceTo(double tx, double ty, double tz) {
            return Math.sqrt((tx - x) * (tx - x) + (ty - y) * (ty - y) + (tz - z) * (tz - z));
        }
    }

    /** How close the client comes to the end of a path. The path itself must end that much closer than the caller wants to be. */
    private static final double WAYPOINT_REACH = 0.65;

    /** Where to go and how. */
    record WalkPlan(double x, Double y, double z, double tolerance, double maxSeconds, boolean sprint, boolean sneak, boolean terrainEdits) {
        static WalkPlan near(double x, double y, double z, double tolerance, double maxSeconds) {
            return new WalkPlan(x, y, z, tolerance, maxSeconds, true, false, false);
        }
    }

    record Walk(boolean arrived, String reason, String engine, int waypoints, PosSnap end, double remaining, double seconds) {}

    /** Makes the caller the one who moves this player. Earlier walks notice and stop. */
    int takeTurn(String player) {
        return turns.merge(player, 1, Integer::sum);
    }

    boolean hasTurn(String player, int turn) {
        return turns.getOrDefault(player, 0) == turn;
    }

    /** The exact name of the player a call is about. */
    String playerName(JsonObject args) {
        return runOnServer(() -> requirePlayer(optString(args, "player")).getName().getString());
    }

    PosSnap readPlayerPos(String playerName) {
        return runOnServer(() -> {
            ServerPlayer p = resolvePlayer(playerName);
            if (p == null) return new PosSnap(false, 0, 0, 0, 0);
            return new PosSnap(true, p.getX(), p.getY(), p.getZ(), p.getFoodData().getFoodLevel());
        });
    }

    private static void sendStop(ServerPlayer player) {
        if (ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerControlPayload.TYPE)) {
            ServerPlayNetworking.send(player, new TerminalPayloads.PlayerControlPayload(
                    "stop", 0, 0, 0, 0f, 0f,
                    false, false, false, false, false, false, false, 0, 0
            ));
        }
    }

    void sendStopControl(String playerName) {
        runOnServer(() -> {
            ServerPlayer p = resolvePlayer(playerName);
            if (p != null) sendStop(p);
            return null;
        });
    }

    private ToolCallResult toolWalkTo(JsonObject args) {
        Double y = args.has("y") && !args.get("y").isJsonNull() ? args.get("y").getAsDouble() : null;
        WalkPlan plan = new WalkPlan(reqDouble(args, "x"), y, reqDouble(args, "z"),
                Math.max(0.6, optDouble(args, "tolerance", 1.5)),
                Math.max(1.0, Math.min(MAX_WAIT_SECONDS, optDouble(args, "maxSeconds", 20.0))),
                optBool(args, "sprint", true), optBool(args, "sneak", false), optBool(args, "allowTerrainEdits", false));
        String player = playerName(args);
        int turn = takeTurn(player);

        if (!optBool(args, "waitForArrival", true)) {
            runOnServer(() -> {
                requireWalkingClient(requirePlayer(player));
                return null;
            });
            Thread.ofVirtual().name("agy-walk-" + player).start(() -> {
                try {
                    Walk walk = walk(player, plan, turn);
                    if (!walk.reason().equals("cancelled") && walk.end().online()) {
                        addTaskEvent(player, "walk_to ended: " + walk.reason() + ", " + round(walk.remaining()) + " blocks from the goal");
                    }
                } catch (RuntimeException e) {
                    addTaskEvent(player, "walk_to failed: " + e.getMessage());
                }
            });
            JsonObject out = new JsonObject();
            out.addProperty("status", "walking_started");
            out.addProperty("player", player);
            out.addProperty("targetX", plan.x());
            if (y != null) out.addProperty("targetY", y);
            out.addProperty("targetZ", plan.z());
            return ToolCallResult.json(out);
        }
        return ToolCallResult.json(toJson(player, walk(player, plan, turn), plan));
    }

    static JsonObject toJson(String player, Walk walk, WalkPlan plan) {
        JsonObject out = new JsonObject();
        out.addProperty("arrived", walk.arrived());
        out.addProperty("reason", walk.reason());
        out.addProperty("player", player);
        out.addProperty("x", round(walk.end().x()));
        out.addProperty("y", round(walk.end().y()));
        out.addProperty("z", round(walk.end().z()));
        out.addProperty("remainingDistance", round(walk.remaining()));
        out.addProperty("engine", walk.engine());
        if (walk.waypoints() > 0) out.addProperty("waypointsComputed", walk.waypoints());
        out.addProperty("elapsedSeconds", Math.round(walk.seconds() * 10.0) / 10.0);
        if (!walk.arrived() && !plan.terrainEdits() && walk.engine().equals("baritone") && !walk.reason().equals("timeout")) {
            out.addProperty("hint", "If there is no open route and digging or bridging is fine here, try again with allowTerrainEdits=true.");
        }
        return out;
    }

    /** Walks there with Baritone or, without it, with the built-in pathfinder. Waits for the end. */
    Walk walk(String player, WalkPlan plan, int turn) {
        Walk walk = plan.sneak() ? null : walkWithBaritone(player, plan, turn);
        return walk != null ? walk : walkBuiltIn(player, plan, turn);
    }

    static JsonObject gotoArgs(WalkPlan plan) {
        JsonObject args = new JsonObject();
        args.addProperty("x", plan.x());
        if (plan.y() != null) args.addProperty("y", plan.y());
        args.addProperty("z", plan.z());
        args.addProperty("tolerance", plan.tolerance());
        args.addProperty("sprint", plan.sprint());
        args.addProperty("allowTerrainEdits", plan.terrainEdits());
        return args;
    }

    private Walk walkWithBaritone(String player, WalkPlan plan, int turn) {
        long start = System.currentTimeMillis();
        CompletableFuture<ClientLink.Reply> pending = askClient(player, "goto", gotoArgs(plan));
        if (pending == null) return null;
        ClientLink.Reply reply = await(pending, plan.maxSeconds());
        if (reply != null && NO_BARITONE.equals(reply.error())) return null;
        String reason;
        if (reply != null) {
            reason = reply.error() != null ? reply.error() : reply.json().get("reason").getAsString();
        } else {
            reason = "timeout";
            if (hasTurn(player, turn)) sendStopControl(player);
        }
        PosSnap end = readPlayerPos(player);
        double remaining = end.distanceTo(plan.x(), plan.y() != null ? plan.y() : end.y(), plan.z());
        return new Walk(reason.equals("arrived"), hasTurn(player, turn) ? reason : "cancelled", "baritone", 0, end, remaining,
                (System.currentTimeMillis() - start) / 1000.0);
    }

    private static void requireWalkingClient(ServerPlayer player) {
        if (!ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerPathPayload.TYPE)
                && !ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerControlPayload.TYPE)) {
            throw new IllegalArgumentException("Player client needs agy-terminal v1.0.11+ for A* pathfinding walk_to.");
        }
    }

    private WalkDispatch dispatchAStarWalk(String playerName, WalkPlan plan, int durationTicks) {
        return runOnServer(() -> {
            ServerPlayer player = requirePlayer(playerName);
            requireWalkingClient(player);
            double targetY = plan.y() != null ? plan.y()
                    : ServerPathfinder.nearestStandableY(player.level(), BlockPos.containing(plan.x(), player.getY(), plan.z()), 32);
            BlockPos goalPos = BlockPos.containing(plan.x(), targetY, plan.z());

            if (ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerPathPayload.TYPE)) {
                ServerPathfinder.PathResult pr = ServerPathfinder.findPath(player.level(), player.blockPosition(), goalPos,
                        Math.max(ServerPathfinder.isStandable(player.level(), goalPos) ? 0.9 : 1.2, plan.tolerance() - WAYPOINT_REACH));
                List<BlockPos> pts = pr.waypoints();
                if (pts.isEmpty()) {
                    pts = List.of(goalPos);
                }
                ServerPlayNetworking.send(player, new TerminalPayloads.PlayerPathPayload(
                        pts, plan.sprint(), plan.sneak(), durationTicks, WAYPOINT_REACH
                ));
                return new WalkDispatch(plan.x(), targetY, plan.z(), pts.size(), pr.reachedGoal(), true);
            }
            ServerPlayNetworking.send(player, new TerminalPayloads.PlayerControlPayload(
                    "walk_to", plan.x(), targetY, plan.z(), 0f, 0f,
                    true, false, false, false, false, plan.sneak(), plan.sprint(),
                    durationTicks, plan.tolerance()
            ));
            return new WalkDispatch(plan.x(), targetY, plan.z(), 1, true, false);
        });
    }

    private Walk walkBuiltIn(String player, WalkPlan plan, int turn) {
        long start = System.currentTimeMillis();
        long deadline = start + (long) (plan.maxSeconds() * 1000.0);
        WalkDispatch dispatch = dispatchAStarWalk(player, plan, (int) Math.round(plan.maxSeconds() * 20.0));
        PosSnap pos = readPlayerPos(player);
        PosSnap anchor = pos;
        long lastProgress = start;
        double closest = pos.distanceTo(dispatch.tx(), dispatch.ty(), dispatch.tz());
        int repaths = 0;
        boolean arrived = false;
        String reason = "timeout";

        while (System.currentTimeMillis() < deadline) {
            if (!sleep(200)) {
                reason = "interrupted";
                break;
            }
            if (!hasTurn(player, turn)) {
                reason = "cancelled";
                break;
            }
            PosSnap cur = readPlayerPos(player);
            if (!cur.online()) {
                return new Walk(false, "player_disconnected", "built-in", dispatch.waypoints(), cur, 0, 0);
            }
            pos = cur;

            double horiz = Math.hypot(dispatch.tx() - pos.x(), dispatch.tz() - pos.z());
            if (horiz <= plan.tolerance() + 0.35 && Math.abs(dispatch.ty() - pos.y()) <= Math.max(2.5, plan.tolerance() + 1.5)) {
                arrived = true;
                reason = "arrived";
                break;
            }

            // Height counts only beyond a jump, or hopping on the spot would look like climbing.
            if (Math.hypot(pos.x() - anchor.x(), pos.z() - anchor.z()) >= 0.45 || Math.abs(pos.y() - anchor.y()) >= 1.5) {
                anchor = pos;
                lastProgress = System.currentTimeMillis();
            } else if (System.currentTimeMillis() - lastProgress >= (dispatch.pathReachedGoal() ? 2400 : 1000)) {
                // Stuck, or at the end of a path that only led part of the way: plan again from here.
                double remaining = pos.distanceTo(dispatch.tx(), dispatch.ty(), dispatch.tz());
                if (remaining < closest - 2) {
                    closest = remaining;
                    repaths = 0;
                }
                if (!dispatch.usesPathfinder() || ++repaths > 3) {
                    reason = dispatch.pathReachedGoal() ? "blocked_or_stuck" : "no_path_found";
                    break;
                }
                lastProgress = System.currentTimeMillis();
                dispatch = dispatchAStarWalk(player, plan, Math.max(20, (int) ((deadline - System.currentTimeMillis()) / 50)));
            }
        }

        if (!reason.equals("cancelled")) {
            sendStopControl(player);
        }
        return new Walk(arrived, reason, "built-in", dispatch.waypoints(), pos,
                Math.hypot(dispatch.tx() - pos.x(), dispatch.tz() - pos.z()), (System.currentTimeMillis() - start) / 1000.0);
    }

    private ToolCallResult toolMovePlayerBlocking(JsonObject args) {
        int durationTicks = Math.max(1, Math.min(600, optInt(args, "durationTicks", 20)));
        boolean wait = optBool(args, "waitForCompletion", durationTicks <= 200);

        takeTurn(playerName(args));
        ToolCallResult startRes = runOnServer(() -> toolMovePlayer(args));
        if (startRes.isError() || !wait) {
            return startRes;
        }
        sleep(durationTicks * 50L + 100L);
        String playerName = optString(args, "player");
        PosSnap pos = readPlayerPos(playerName);
        JsonObject out = new JsonObject();
        out.addProperty("status", "completed");
        out.addProperty("durationTicks", durationTicks);
        if (pos.online()) {
            out.addProperty("x", round(pos.x()));
            out.addProperty("y", round(pos.y()));
            out.addProperty("z", round(pos.z()));
        }
        return ToolCallResult.json(out);
    }

    /** Walks up to the entity that the call names, if it is farther away than the range. */
    void approachEntity(JsonObject args, double desiredRange) {
        String player = playerName(args);
        double maxRange = Math.max(4.0, Math.min(24.0, optDouble(args, "maxRange", 12.0)));
        Vec3 target = runOnServer(() -> {
            ServerPlayer p = requirePlayer(player);
            List<Entity> found = findEntities(p, maxRange, args, e -> e instanceof LivingEntity);
            return found.isEmpty() || found.getFirst().distanceTo(p) <= desiredRange ? null : found.getFirst().position();
        });
        if (target != null) {
            walk(player, WalkPlan.near(target.x, target.y, target.z, 2.5, 8), takeTurn(player));
        }
    }

    /** Walks within reach of a block, if it is farther away than that. */
    void approachBlock(String player, BlockPos pos, double maxDistance, double maxSeconds) {
        double distance = readPlayerPos(player).distanceTo(pos.getX() + 0.5, pos.getY() - 0.5, pos.getZ() + 0.5);
        if (distance > 4.5 && distance <= maxDistance) {
            walk(player, WalkPlan.near(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, 2.8, maxSeconds), takeTurn(player));
        }
    }

    private ToolCallResult toolMovePlayer(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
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
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolStopPlayerControl(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
        takeTurn(player.getName().getString());
        sendStop(player);
        JsonObject out = new JsonObject();
        out.addProperty("status", "stopped");
        out.addProperty("player", player.getName().getString());
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolLookAt(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));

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
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolFollowEntity(JsonObject args) {
        String playerName = playerName(args);
        double distance = Math.max(1.2, Math.min(20.0, optDouble(args, "distance", 2.5)));
        boolean sprint = optBool(args, "sprint", true);
        int durationTicks = (int) Math.round(Math.max(1.0, Math.min(600.0, optDouble(args, "durationSeconds", 60.0))) * 20.0);

        Entity target = runOnServer(() -> {
            ServerPlayer player = requirePlayer(playerName);
            if (!ServerPlayNetworking.canSend(player, TerminalPayloads.PlayerActionPayload.TYPE)) {
                throw new IllegalArgumentException("Player client needs agy-terminal v1.0.6+ for follow_entity.");
            }
            String targetPlayerName = optString(args, "targetPlayer");
            if (targetPlayerName != null && !targetPlayerName.isBlank()) {
                ServerPlayer other = server.getPlayerList().getPlayerByName(targetPlayerName.trim());
                if (other == null || other == player || other.level() != player.level()) {
                    throw new IllegalArgumentException("Target player not found in the same dimension: " + targetPlayerName);
                }
                return other;
            }
            List<Entity> found = findEntities(player, 64.0, args, e -> e instanceof LivingEntity);
            if (found.isEmpty()) {
                throw new IllegalArgumentException("No matching entity found within 64 blocks to follow.");
            }
            return found.getFirst();
        });
        takeTurn(playerName);

        JsonObject task = new JsonObject();
        task.addProperty("entityId", target.getId());
        task.addProperty("distance", distance);
        task.addProperty("sprint", sprint);
        task.addProperty("maxTicks", durationTicks);
        boolean baritone = runTask(playerName, "follow", task, 1.5) != null;
        if (!baritone) {
            runOnServer(() -> {
                ServerPlayNetworking.send(requirePlayer(playerName), new TerminalPayloads.PlayerActionPayload(
                        "follow", "continuous", 1, durationTicks, target.getId(), distance, sprint
                ));
                return null;
            });
        }

        JsonObject out = new JsonObject();
        out.addProperty("status", "following");
        out.addProperty("player", playerName);
        out.addProperty("targetName", target.getName().getString());
        out.addProperty("targetType", typeId(target));
        out.addProperty("targetUuid", target.getStringUUID());
        out.addProperty("followDistance", distance);
        out.addProperty("engine", baritone ? "baritone" : "built-in");
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolTeleportPlayer(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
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
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolMountEntity(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));

        double maxRange = Math.max(1.0, Math.min(16.0, optDouble(args, "maxRange", 6.0)));
        List<Entity> found = findEntities(player, maxRange, args, e -> {
            String id = typeId(e);
            return id.contains("boat") || id.contains("raft") || id.contains("minecart")
                    || id.contains("horse") || id.contains("donkey") || id.contains("mule")
                    || id.contains("camel") || id.contains("llama") || id.contains("strider") || id.contains("pig");
        });

        if (found.isEmpty()) {
            return ToolCallResult.error("No ridable entity found within " + maxRange + " blocks.");
        }
        Entity vehicle = found.getFirst();
        boolean mounted = player.startRiding(vehicle);

        JsonObject out = new JsonObject();
        out.addProperty("mounted", mounted);
        out.addProperty("vehicle", vehicle.getName().getString());
        out.addProperty("type", typeId(vehicle));
        out.addProperty("uuid", vehicle.getStringUUID());
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolDismount(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
        boolean wasPassenger = player.isPassenger();
        player.stopRiding();

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("wasPassenger", wasPassenger);
        out.addProperty("isPassengerNow", player.isPassenger());
        return ToolCallResult.json(out);
    }
}
