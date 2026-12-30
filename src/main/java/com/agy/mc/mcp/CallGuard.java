package com.agy.mc.mcp;

import com.agy.mc.agent.ClientLink;
import com.agy.mc.agent.EventFeed;
import com.agy.mc.agent.GameEvents;
import com.agy.mc.agent.RunningCalls;
import com.agy.mc.mcp.tools.ToolEnv;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Surrounds every tool call: keeps UnionClef's self-defense awake during the AI's turn, lets danger end long tools, and
 * adds urgent news to the answer. All of it works with /agy auto off, and costs the model nothing while it is idle.
 */
final class CallGuard {
    /** Longer than any tool takes. */
    private static final int WORKING_TICKS = 20 * 90;
    /** For the model to think before its next call. */
    private static final int THINKING_TICKS = 20 * 30;

    /** Tools that take a while and are not themselves the answer to danger, as attack_entity is. */
    static final Set<String> INTERRUPTIBLE = Set.of("walk_to", "move_player", "mine_block", "unionclef_command", "manage_container",
            "interact_entity", "use_item");

    private final ToolEnv env;

    CallGuard(ToolEnv env) {
        this.env = env;
    }

    ToolCallResult around(String tool, JsonObject args, String caller, Supplier<ToolCallResult> work) {
        RunningCalls.Call call = begin(tool, args, caller);
        ToolCallResult result;
        try {
            result = ScopedValue.where(ServerThread.CALL, call).call(work::get);
        } finally {
            env.calls().end(call);
        }
        try {
            JsonObject news = ServerThread.runOn(env.server(), () -> wrapUp(call), 15, 30);
            return news.isEmpty() ? result : attach(news, result);
        } catch (IllegalStateException e) {
            return result; // the server is too busy, but the tool has done its work
        }
    }

    private RunningCalls.Call begin(String tool, JsonObject args, String caller) {
        return ServerThread.runOn(env.server(), () -> {
            String named = args.has("player") && args.get("player").isJsonPrimitive() ? args.get("player").getAsString().trim() : "";
            List<ServerPlayer> online = env.server().getPlayerList().getPlayers();
            ServerPlayer owner = caller != null ? env.server().getPlayerList().getPlayerByName(caller) : online.size() == 1 ? online.getFirst() : null;
            ServerPlayer subject = named.isEmpty() ? owner : env.server().getPlayerList().getPlayerByName(named);
            if (tool.equals("stop_player_control")) {
                if (subject != null) keepAwake(subject, 0, false);
            } else if (owner != null) {
                keepAwake(owner, WORKING_TICKS, false);
            }
            UUID id = subject == null ? null : subject.getUUID();
            Runnable stop = id == null || !INTERRUPTIBLE.contains(tool) ? null : () -> {
                ServerPlayer player = env.server().getPlayerList().getPlayer(id);
                // UnionClef fights and then goes on with its job, so there only the wait ends.
                if (player != null && !tool.equals("unionclef_command")) ClientLink.tell(player, "stop", new JsonObject());
            };
            return env.calls().start(owner == null ? null : owner.getUUID(), id, stop);
        }, 15, 30);
    }

    private JsonObject wrapUp(RunningCalls.Call call) {
        ServerPlayer owner = call.owner() == null ? null : env.server().getPlayerList().getPlayer(call.owner());
        if (owner != null && !env.calls().isActive(call.owner())) keepAwake(owner, THINKING_TICKS, true);

        JsonObject news = new JsonObject();
        ServerPlayer about = owner;
        if (call.emergency() != null) {
            call.stop().run(); // again, for a step that began at the same moment
            call.emergency().entrySet().forEach(e -> news.add(e.getKey(), e.getValue()));
            about = env.server().getPlayerList().getPlayer(call.subject());
        }
        List<EventFeed.Event> alerts = List.of();
        if (owner != null) {
            GameEvents.update(owner);
            alerts = env.events().takeAlerts(call.owner());
        }
        if (about != null && (!news.isEmpty() || !alerts.isEmpty())) {
            JsonObject urgent = new JsonObject();
            urgent.addProperty("health", Math.round(about.getHealth() * 10) / 10.0);
            urgent.addProperty("maxHealth", about.getMaxHealth());
            urgent.addProperty("food", about.getFoodData().getFoodLevel());
            JsonArray events = new JsonArray();
            for (EventFeed.Event alert : alerts) {
                JsonObject event = new JsonObject();
                event.addProperty("type", alert.type());
                event.addProperty("text", alert.text());
                event.addProperty("secondsAgo", (System.currentTimeMillis() - alert.timeMillis()) / 1000);
                events.add(event);
            }
            urgent.add("events", events);
            news.add("urgentAlerts", urgent);
        }
        return news;
    }

    /** The news comes first, so that the model cannot miss it behind a long result. */
    static ToolCallResult attach(JsonObject news, ToolCallResult result) {
        JsonObject out = news.deepCopy();
        try {
            JsonParser.parseString(result.text()).getAsJsonObject().entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
        } catch (JsonParseException | IllegalStateException e) {
            return new ToolCallResult(result.text() + "\n" + news, result.isError(), result.jpeg());
        }
        return new ToolCallResult(ToolCallResult.json(out).text(), result.isError(), result.jpeg());
    }

    private static void keepAwake(ServerPlayer player, int ticks, boolean shorten) {
        JsonObject lease = new JsonObject();
        lease.addProperty("ticks", ticks);
        lease.addProperty("shorten", shorten);
        ClientLink.tell(player, "lease", lease);
    }
}
