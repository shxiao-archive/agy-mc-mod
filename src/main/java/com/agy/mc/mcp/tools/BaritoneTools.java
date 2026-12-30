package com.agy.mc.mcp.tools;

import com.agy.mc.agent.ClientLink;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.Map;

/** Direct access to the Baritone mod on the player's client. The walking and collecting tools use it by themselves. */
public final class BaritoneTools extends ToolSet {
    private static final String WAIT_DESC = "Seconds to wait for the end (default and max " + MAX_WAIT_SECONDS + ", 0 returns at once). It goes on in the background after that.";
    private static final String INSTALL_HINT = "This needs the Baritone mod (baritone-api-fabric for Minecraft 26.2) next to agy-terminal 2.0+ in the player's client mods folder.";

    private final NavigationTools navigation;
    private final SurvivalTools survival;

    public BaritoneTools(ToolEnv env, NavigationTools navigation, SurvivalTools survival) {
        super(env);
        this.navigation = navigation;
        this.survival = survival;
    }

    @Override
    public List<McpTool> tools() {
        return List.of(new McpTool(
                "baritone_goto",
                "Travel to coordinates with Baritone, also over long distances and through unloaded terrain. May dig through obstacles and place throwaway blocks to bridge or climb; use walk_to near buildings. Without Baritone it walks with the built-in pathfinder.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "x", prop("number", "Destination X"),
                        "y", prop("number", "Destination Y (optional; any height if omitted)"),
                        "z", prop("number", "Destination Z"),
                        "tolerance", prop("number", "Arrival distance in blocks (default 1)"),
                        "allowTerrainEdits", prop("boolean", "Allow digging and placing blocks on the way (default true)"),
                        "waitSeconds", prop("number", WAIT_DESC)
                ), List.of("x", "z")),
                this::toolGoto
        ), new McpTool(
                "baritone_mine",
                "Mine blocks of the given kinds with Baritone, digging tunnels to ores it knows of in the loaded chunks. collect_resource does the same with friendlier names. Without Baritone it collects what can be reached on foot.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "blocks", prop("string", "Block IDs separated by commas, e.g. minecraft:iron_ore,minecraft:deepslate_iron_ore"),
                        "count", prop("integer", "Stop after this many items (default 0: go on until baritone_cancel)"),
                        "waitSeconds", prop("number", WAIT_DESC)
                ), List.of("blocks")),
                args -> {
                    List<String> blocks = optStrings(args, "blocks");
                    if (blocks.isEmpty()) return ToolCallResult.error("Missing required string parameter: blocks");
                    return survival.collect(navigation.playerName(args), blocks, Math.max(0, Math.min(2304, optInt(args, "count", 0))), 32,
                            waitSeconds(args, "waitSeconds", MAX_WAIT_SECONDS));
                }
        ), new McpTool(
                "baritone_explore",
                "Let Baritone walk through land that has not been visited yet, circling outwards from a point, until baritone_cancel.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "x", prop("integer", "Centre X (default: the player's position)"),
                        "z", prop("integer", "Centre Z"),
                        "waitSeconds", prop("number", "Seconds to wait before returning (default 3)")
                ), List.of()),
                args -> task("explore", args, 3)
        ), new McpTool(
                "baritone_farm",
                "Let Baritone harvest and replant ripe crops around the player until baritone_cancel.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "range", prop("integer", "Only within this many blocks (default 32)"),
                        "waitSeconds", prop("number", "Seconds to wait before returning (default 3)")
                ), List.of()),
                args -> task("farm", args, 3)
        ), new McpTool(
                "baritone_command",
                "Run any Baritone chat command without its '#' prefix, for what the other tools do not cover (e.g. 'surface', 'waypoints list', 'set allowParkour true', 'build house.schem'). Returns what Baritone printed.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "command", prop("string", "Baritone command, e.g. 'help' for the list")
                ), List.of("command")),
                args -> {
                    reqString(args, "command");
                    navigation.takeTurn(navigation.playerName(args));
                    return ask("baritone_command", args);
                }
        ), new McpTool(
                "baritone_status",
                "What Baritone and the other client-side tasks are doing right now: active process, goal, estimated time and Baritone's last messages.",
                schema(Map.of("player", prop("string", PLAYER_DESC)), List.of()),
                args -> ask("status", args)
        ), new McpTool(
                "baritone_cancel",
                "Stop Baritone and every other client-side task (same as stop_player_control).",
                schema(Map.of("player", prop("string", PLAYER_DESC)), List.of()),
                args -> {
                    String player = navigation.playerName(args);
                    navigation.takeTurn(player);
                    navigation.sendStopControl(player);
                    JsonObject out = new JsonObject();
                    out.addProperty("status", "cancelled");
                    return ToolCallResult.json(out);
                }
        ));
    }

    private ToolCallResult toolGoto(JsonObject args) {
        String player = navigation.playerName(args);
        Double y = args.has("y") && !args.get("y").isJsonNull() ? args.get("y").getAsDouble() : null;
        NavigationTools.WalkPlan plan = new NavigationTools.WalkPlan(reqDouble(args, "x"), y, reqDouble(args, "z"),
                Math.max(1, optDouble(args, "tolerance", 1)), MAX_WAIT_SECONDS, true, false, optBool(args, "allowTerrainEdits", true));
        double wait = waitSeconds(args, "waitSeconds", MAX_WAIT_SECONDS);
        int turn = navigation.takeTurn(player);
        JsonObject result = runTask(player, "goto", NavigationTools.gotoArgs(plan), Math.max(1.5, wait));
        if (result == null) {
            return ToolCallResult.json(NavigationTools.toJson(player, navigation.walk(player, plan, turn), plan));
        }
        NavigationTools.PosSnap at = navigation.readPlayerPos(player);
        result.addProperty("x", round(at.x()));
        result.addProperty("y", round(at.y()));
        result.addProperty("z", round(at.z()));
        result.addProperty("remainingDistance", round(at.distanceTo(plan.x(), y != null ? y : at.y(), plan.z())));
        result.addProperty("engine", "baritone");
        return ToolCallResult.json(result);
    }

    private ToolCallResult task(String op, JsonObject args, double defaultWait) {
        String player = navigation.playerName(args);
        navigation.takeTurn(player);
        // Even with no wait, the client gets a moment to say that it cannot do this.
        JsonObject result = runTask(player, op, args, Math.max(1.5, waitSeconds(args, "waitSeconds", defaultWait)));
        return result == null ? ToolCallResult.error(INSTALL_HINT) : ToolCallResult.json(result);
    }

    private ToolCallResult ask(String op, JsonObject args) {
        var pending = askClient(optString(args, "player"), op, args);
        if (pending == null) return ToolCallResult.error(INSTALL_HINT);
        ClientLink.Reply reply = await(pending, 10);
        if (reply == null) return ToolCallResult.error("The player's client did not answer.");
        if (NO_BARITONE.equals(reply.error())) return ToolCallResult.error(INSTALL_HINT);
        return reply.error() != null ? ToolCallResult.error(reply.error()) : ToolCallResult.json(reply.json());
    }
}
