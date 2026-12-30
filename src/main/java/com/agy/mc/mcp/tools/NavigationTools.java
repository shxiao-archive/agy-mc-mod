package com.agy.mc.mcp.tools;

import com.agy.mc.agent.ClientLink;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.google.gson.JsonObject;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Moving the player around. The other tools use it to get within reach of something. */
public final class NavigationTools extends ToolSet {
    private static final List<String> MOVEMENT_KEYS = List.of("forward", "backward", "left", "right", "jump", "sneak", "sprint");

    public NavigationTools(ToolEnv env) {
        super(env);
    }

    @Override
    public List<McpTool> tools() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool(
                "walk_to",
                "Walk the player to (x, y, z) and wait until they arrive. This is the default way to get anywhere: UnionClef plans a route around walls, water, lava and drops, climbs ladders and opens doors. Never digs or places blocks, so buildings stay intact; unionclef_command '@goto x y z' does both where there is no open route.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "x", prop("number", "Destination X"),
                        "y", prop("number", "Destination Y, where the feet will be (optional; without it any height at x/z will do)"),
                        "z", prop("number", "Destination Z"),
                        "tolerance", prop("number", "Arrival distance in blocks (default 1.5)"),
                        "maxSeconds", prop("number", "Maximum travel duration in seconds (default 20, max " + MAX_WAIT_SECONDS + ", or 600 without waiting)"),
                        "waitForArrival", prop("boolean", "Wait until the player arrives or gets stuck (default true). Otherwise an event tells the end.")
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
                this::toolMovePlayer
        ));
        tools.add(new McpTool(
                "stop_player_control",
                "Immediately stop everything the AI makes the player do, including UnionClef and its self-defense, and release all keys.",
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

    private static JsonObject goal(double x, Double y, double z, int range) {
        JsonObject goal = new JsonObject();
        goal.addProperty("x", x);
        if (y != null) goal.addProperty("y", y);
        goal.addProperty("z", z);
        goal.addProperty("range", range);
        return goal;
    }

    private ToolCallResult toolWalkTo(JsonObject args) {
        double x = reqDouble(args, "x");
        Double y = args.has("y") && !args.get("y").isJsonNull() ? args.get("y").getAsDouble() : null;
        double z = reqDouble(args, "z");
        int range = (int) Math.max(0, Math.min(16, optDouble(args, "tolerance", 1.5)));
        boolean wait = optBool(args, "waitForArrival", true);
        double maxSeconds = Math.max(1, Math.min(wait ? MAX_WAIT_SECONDS : 600, optDouble(args, "maxSeconds", 20)));
        String player = playerName(args);

        long start = System.currentTimeMillis();
        JsonObject out = runTask(player, "walk", goal(x, y, z, range), maxSeconds, wait ? maxSeconds + 3 : 0, "walk_to");
        boolean finished = out.has("reason");
        if (finished) out.addProperty("arrived", out.get("reason").getAsString().equals("arrived"));
        Vec3 at = addPosition(out, player);
        out.addProperty("remainingDistance", round(Math.sqrt(at.distanceToSqr(x, y == null ? at.y : y, z))));
        out.addProperty("elapsedSeconds", Math.round((System.currentTimeMillis() - start) / 100.0) / 10.0);
        if (finished && out.get("reason").getAsString().equals("stuck")) {
            out.addProperty("hint", "There is no open route. Check the y, or use unionclef_command '@goto x y z' if digging and bridging is fine here.");
        }
        return ToolCallResult.json(out);
    }

    /**
     * Walks closer to something that is out of reach.
     * @param reach distance from which nothing needs to be done
     * @param range how close to get otherwise
     */
    void approach(String player, Vec3 target, double reach, int range) {
        if (runOnServer(() -> requirePlayer(player).position().distanceTo(target)) <= reach) return;
        runTask(player, "walk", goal(target.x, target.y, target.z, range), 20, 23, "walk");
        endIfInterrupted();
    }

    private ToolCallResult toolMovePlayer(JsonObject args) {
        int ticks = Math.max(1, Math.min(600, optInt(args, "durationTicks", 20)));
        JsonObject keys = new JsonObject();
        MOVEMENT_KEYS.forEach(key -> keys.addProperty(key, optBool(args, key, false)));
        keys.addProperty("ticks", ticks);
        String player = playerName(args);
        JsonObject out = runTask(player, "hold", keys, 60, optBool(args, "waitForCompletion", ticks <= 200) ? ticks / 20.0 + 3 : 0, "move_player");
        addPosition(out, player);
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolStopPlayerControl(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
        if (!ClientLink.supports(player)) return ToolCallResult.error(CLIENT_HINT);
        ClientLink.tell(player, "stop", new JsonObject());
        JsonObject out = new JsonObject();
        out.addProperty("status", "stopped");
        out.addProperty("player", player.getName().getString());
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolLookAt(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
        if (args.has("x") && args.has("y") && args.has("z")) {
            player.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(reqDouble(args, "x"), reqDouble(args, "y"), reqDouble(args, "z")));
        } else if (args.has("yaw") || args.has("pitch")) {
            float yaw = (float) optDouble(args, "yaw", player.getYRot());
            float pitch = (float) Math.max(-90.0, Math.min(90.0, optDouble(args, "pitch", player.getXRot())));
            player.teleportTo(player.level(), player.getX(), player.getY(), player.getZ(), Set.of(), yaw, pitch, false);
        } else {
            return ToolCallResult.error("Provide either (x, y, z) or (yaw, pitch).");
        }

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("yaw", Math.round(player.getYRot() * 10.0) / 10.0);
        out.addProperty("pitch", Math.round(player.getXRot() * 10.0) / 10.0);
        out.addProperty("facing", player.getDirection().getName());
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
