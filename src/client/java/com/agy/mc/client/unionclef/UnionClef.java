package com.agy.mc.client.unionclef;

import adris.altoclef.AltoClef;
import adris.altoclef.Settings;
import adris.altoclef.butler.ButlerConfig;
import adris.altoclef.control.Nav;
import adris.altoclef.tasks.construction.DestroyBlockTask;
import adris.altoclef.tasks.entity.KillEntityTask;
import adris.altoclef.tasks.movement.GetToXZTask;
import adris.altoclef.tasks.movement.GetWithinRangeOfBlockTask;
import adris.altoclef.tasks.movement.IdleTask;
import adris.altoclef.tasksystem.Task;
import adris.altoclef.tasksystem.TaskChain;
import adris.altoclef.util.helpers.ConfigHelper;
import baritone.api.BaritoneAPI;
import com.agy.mc.AgyTerminalMod;
import com.agy.mc.client.ClientTask;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import kaptainwutax.tungsten.TungstenConfig;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Moves, fights, gathers and crafts through UnionClef, and keeps its own defence awake while the model thinks. */
public final class UnionClef {
    private static final int MAX_MESSAGES = 40;
    private static final int MAX_LISTED_TASKS = 12;
    /** How long a walk may stay on the spot before it counts as stuck. Planning a long way takes a few seconds. */
    private static final int STUCK_TICKS = 20 * 8;
    /** UnionClef keeps running for a moment after a fight, until this many ticks of peace. */
    private static final int SETTLE_TICKS = 3;

    private final AltoClef mod = AltoClef.getInstance();
    private final List<String> messages = new ArrayList<>();
    private int messageCount;
    private Object closedGateway;
    private boolean guarding;
    private int settle;
    private boolean overlayHidden;

    UnionClef() {
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!mod.isInitialized()) return;
            String text = message.getString().replaceAll("§.", "");
            String prefix = mod.getModSettings().getChatLogPrefix();
            if (!text.startsWith(prefix)) return;
            messages.add(cut(text.substring(prefix.length())));
            messageCount++;
            if (messages.size() > MAX_MESSAGES) messages.removeFirst();
        });
    }

    /** Runs every tick, because UnionClef turns much of this back on whenever it loads its settings. */
    public void secure() {
        if (!mod.isInitialized()) return;
        if (mod.getGateway() != closedGateway) {
            closedGateway = mod.getGateway();
            mod.stopPythonSender(); // a port where any program on this computer could steer the game, without a password
        }
        ButlerConfig.getInstance().autoJoin = false; // chat lines that any player can write would steer this one
        Settings settings = mod.getModSettings();
        if (settings.isMcpEnabled()) {
            settings.setMcpEnabled(false); // it would listen to the whole network, and agy has its own
            ConfigHelper.saveConfig(Settings.SETTINGS_PATH, settings);
            AgyTerminalMod.LOGGER.warn("UnionClef's own MCP server was turned on. It is off from the next start of the game.");
        }
        BaritoneAPI.getSettings().chatControl.value = false; // or words like "stop" and "help" would never reach the other players
        settings.setAutoEat(true);
        settings.setMobDefense(true);
        settings.setMinimumFoodAllowed(0); // it eats what it carries, but does not leave a job to look for food
        settings.setFoodUnitsToCollect(0);
    }

    /** Its defence, eating and escaping only work while it has something to do, so let it stand by. */
    public void guard(boolean on) {
        if (!mod.isInitialized()) return;
        guarding &= current() instanceof IdleTask;
        if (on && current() == null) {
            mod.getUserTaskChain().signalNextTaskToBeIdleTask(); // or it would announce this in the chat
            mod.runUserTask(new IdleTask());
            guarding = true;
        } else if (!on && guarding) {
            stop();
        }
        if (isDefending()) {
            settle = SETTLE_TICKS;
        } else if (settle > 0 && --settle == 0 && guarding) {
            stopMoving(); // after a won fight it would otherwise run on in the last direction
        }
    }

    boolean isWorking() {
        return mod.isInitialized() && mod.getTaskRunner().isActive();
    }

    public boolean isDefending() {
        return isWorking() && mod.getTaskRunner().getCurrentTaskChain() == mod.getMobDefenseChain();
    }

    public void stop() {
        if (!mod.isInitialized()) return;
        guarding = false;
        mod.stopTasks();
        stopMoving();
    }

    private void stopMoving() {
        Nav.cancelAll();
        mod.getInputControls().releaseAll();
    }

    private Task current() {
        return mod.getUserTaskChain().getCurrentTask();
    }

    public ClientTask start(Minecraft client, String op, JsonObject args) {
        if (!mod.isInitialized()) throw new IllegalStateException("UnionClef has not finished loading yet.");
        return switch (op) {
            case "command" -> new Run(args.get("command").getAsString());
            case "walk" -> {
                BlockPos to = BlockPos.containing(args.get("x").getAsDouble(), args.has("y") ? args.get("y").getAsDouble() : 0, args.get("z").getAsDouble());
                yield new Run(args.has("y") ? new GetWithinRangeOfBlockTask(to, args.get("range").getAsInt()) : new GetToXZTask(to.getX(), to.getZ()), "arrived", null);
            }
            case "break" -> {
                BlockPos pos = new BlockPos(args.get("x").getAsInt(), args.get("y").getAsInt(), args.get("z").getAsInt());
                yield new Run(new DestroyBlockTask(pos), "broken", () -> client.level.getBlockState(pos).isAir());
            }
            case "attack" -> {
                Entity target = client.level.getEntity(args.get("entityId").getAsInt());
                if (target == null) throw new IllegalArgumentException("The player's game does not see this entity. Get closer first.");
                yield new Run(new KillEntityTask(target), "target_gone", () -> !target.isAlive());
            }
            default -> throw new IllegalArgumentException(op);
        };
    }

    public JsonObject status() {
        JsonObject out = new JsonObject();
        out.addProperty("version", UnionClefLink.version());
        if (!mod.isInitialized()) {
            out.addProperty("doing", "still loading");
            return out;
        }
        out.addProperty("doing", mod.getTaskRunner().statusReport.trim()); // the chain in charge, such as Mob Defense
        JsonArray tasks = new JsonArray();
        TaskChain chain = mod.getTaskRunner().getCurrentTaskChain();
        if (mod.getTaskRunner().isActive() && chain != null) {
            chain.getTasks().stream().limit(MAX_LISTED_TASKS).forEach(task -> tasks.add(cut(task.toString().trim())));
        }
        if (isDefending() && current() != null) out.addProperty("goesOnWith", cut(current().toString().trim()));
        out.add("tasks", tasks);
        out.add("lastMessages", messagesSince(messageCount - 5));
        return out;
    }

    /** The job and the step it is at, in few words. Empty without a job. */
    public String summary() {
        TaskChain chain = isWorking() ? mod.getTaskRunner().getCurrentTaskChain() : null;
        if (chain == null || chain.getTasks().isEmpty()) return "";
        String job = chain.getTasks().getFirst().toString().trim();
        String step = chain.getTasks().getLast().toString().trim();
        return job.equals(step) ? job : job + " > " + step;
    }

    /** Its list of tasks in the corner reaches into the status bar, which shows the same in short. */
    public void hideOverlay(boolean hide) {
        if (!mod.isInitialized() || hide == overlayHidden || hide && !mod.getModSettings().shouldShowTaskChain()) return;
        mod.getModSettings().setShowTaskChains(!hide);
        overlayHidden = hide;
    }

    private static String cut(String text) {
        return text.length() > 200 ? text.substring(0, 200) + "…" : text;
    }

    private JsonArray messagesSince(int count) {
        JsonArray out = new JsonArray();
        messages.stream().skip(Math.max(0, messages.size() - (messageCount - count))).forEach(out::add);
        return out;
    }

    /** One job for UnionClef, from its start to its end. */
    private final class Run implements ClientTask {
        private final String success;
        /** Whether the goal is reached; null leaves that to UnionClef's own task. */
        private final BooleanSupplier reached;
        /** Walks and single blocks leave everything else as it is; commands may dig and bridge. */
        private final boolean gentle;
        private final int firstMessage = messageCount;
        private final boolean breakBefore = BaritoneAPI.getSettings().allowBreak.value;
        private final boolean placeBefore = BaritoneAPI.getSettings().allowPlace.value;
        private Task goal;
        private int commandsLeft;
        private JsonObject end;
        private Vec3 anchor;
        private int still;

        Run(Task task, String success, BooleanSupplier reached) {
            this.success = success;
            this.reached = reached;
            gentle = true;
            allowTerrainEdits(false, false);
            mod.runUserTask(task, this::onEnd);
            goal = current(); // an equal task that was already there stays in place
        }

        Run(String line) {
            success = "finished";
            reached = null;
            gentle = false;
            commandsLeft = line.split(";").length;
            Task before = current();
            String prefix = mod.getModSettings().getCommandPrefix();
            AltoClef.getCommandExecutor().execute(prefix + line, this::onEnd, error -> {
                end = ClientTask.end("error");
                end.addProperty("error", error.getMessage());
            });
            if (current() != before || !guarding) goal = current();
            if (end == null && goal == null) end = ClientTask.end(success); // an order without a job, such as @pause
        }

        /** UnionClef calls this at the end of a job, but also when something else ended it, and not always then. */
        private void onEnd() {
            if (end != null) return;
            boolean done = reached != null ? reached.getAsBoolean() : goal == null || goal.isFinished();
            end = ClientTask.end(done ? success : "stopped");
        }

        @Override
        public JsonObject tick(Minecraft client, LocalPlayer player) {
            if (end == null && reached != null && reached.getAsBoolean()) end = ClientTask.end(success);
            if (end == null && current() != goal) {
                if (current() != null && --commandsLeft > 0) goal = current(); // the next part of "a; b"
                else end = ClientTask.end(current() == null ? "stopped" : "replaced");
            }
            if (end == null && gentle && isStuck(player)) end = ClientTask.end("stuck");
            if (end != null && messageCount > firstMessage) end.add("messages", messagesSince(firstMessage));
            return end;
        }

        private boolean isStuck(LocalPlayer player) {
            if (anchor == null || isDefending() || client().gameMode.isDestroying() || player.position().distanceTo(anchor) > 1) {
                anchor = player.position();
                still = 0;
            }
            return ++still > STUCK_TICKS;
        }

        private static Minecraft client() {
            return Minecraft.getInstance();
        }

        @Override
        public void close(Minecraft client) {
            if (current() != null && current() == goal) stop();
            if (gentle) allowTerrainEdits(breakBefore, placeBefore);
        }

        private static void allowTerrainEdits(boolean dig, boolean place) {
            BaritoneAPI.getSettings().allowBreak.value = dig;
            BaritoneAPI.getSettings().allowPlace.value = place;
            TungstenConfig.get().allowBreak = dig; // its other pathfinder, if the player chose that one
            TungstenConfig.get().allowPlace = place;
        }
    }
}
