package com.agy.mc.client.baritone;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.process.IBaritoneProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BlockOptionalMetaLookup;
import com.agy.mc.client.control.ClientTask;
import com.agy.mc.client.control.MoveKeys;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Drives Baritone through its public API. */
public final class BaritoneMotor {
    private static final int MAX_MESSAGES = 60;

    private final IBaritone baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
    private final Settings settings = BaritoneAPI.getSettings();
    private final List<String> messages = new ArrayList<>();
    private int messageCount;
    private boolean paused;

    BaritoneMotor() {
        Consumer<Component> show = settings.logger.value;
        settings.logger.value = message -> {
            messages.add(message.getString().replaceFirst("^\\[B(aritone)?] ", ""));
            messageCount++;
            if (messages.size() > MAX_MESSAGES) messages.removeFirst();
            show.accept(message);
        };
        baritone.getPathingControlManager().registerProcess(new Pause());
    }

    /** Baritone waits while a reflex has the controls, and goes on afterwards. */
    public void setPaused(boolean paused) {
        this.paused = paused;
    }

    public boolean isBusy() {
        return baritone.getPathingControlManager().mostRecentInControl().filter(process -> !(process instanceof Pause)).isPresent();
    }

    public void cancel() {
        if (baritone.getPlayerContext().player() == null) return; // it stops by itself after leaving a world
        baritone.getPathingBehavior().cancelEverything();
    }

    public ClientTask start(LocalPlayer player, String op, JsonObject args) {
        cancel();
        List<Runnable> undo = new ArrayList<>();
        override(undo, settings.allowInventory, true); // tools and blocks may come from the main inventory
        return switch (op) {
            case "goto" -> {
                Goal goal = args.has("y")
                        ? new GoalNear(BlockPos.containing(args.get("x").getAsDouble(), args.get("y").getAsDouble(), args.get("z").getAsDouble()),
                                (int) args.get("tolerance").getAsDouble())
                        : new GoalXZ((int) Math.floor(args.get("x").getAsDouble()), (int) Math.floor(args.get("z").getAsDouble()));
                if (!args.get("allowTerrainEdits").getAsBoolean()) {
                    override(undo, settings.allowBreak, false);
                    override(undo, settings.allowPlace, false);
                }
                if (!args.get("sprint").getAsBoolean()) override(undo, settings.allowSprint, false);
                baritone.getCustomGoalProcess().setGoalAndPath(goal);
                yield new Run(baritone.getCustomGoalProcess()::isActive,
                        () -> goal.isInGoal(baritone.getPlayerContext().playerFeet()) ? "arrived" : "no_path_found", undo);
            }
            case "mine" -> {
                String[] names = args.getAsJsonArray("blocks").asList().stream().map(JsonElement::getAsString).toArray(String[]::new);
                BlockOptionalMetaLookup wanted = new BlockOptionalMetaLookup(names);
                int count = args.get("count").getAsInt();
                int target = count + carried(player, wanted); // Baritone counts what is in the inventory, not what is new
                baritone.getMineProcess().mine(count > 0 ? target : 0, wanted);
                yield new Run(baritone.getMineProcess()::isActive,
                        () -> count > 0 && carried(player, wanted) >= target ? "collected" : "stopped", undo);
            }
            case "follow" -> {
                int id = args.get("entityId").getAsInt();
                override(undo, settings.followRadius, Math.max(1, (int) Math.round(args.get("distance").getAsDouble())));
                if (!args.get("sprint").getAsBoolean()) override(undo, settings.allowSprint, false);
                baritone.getFollowProcess().follow(entity -> entity.getId() == id);
                yield new Run(() -> {
                    Entity target = Minecraft.getInstance().level.getEntity(id);
                    return target != null && target.isAlive() && baritone.getFollowProcess().currentFilter() != null;
                }, () -> "target_gone_or_stopped", undo);
            }
            case "explore" -> {
                baritone.getExploreProcess().explore(args.has("x") ? args.get("x").getAsInt() : player.getBlockX(),
                        args.has("z") ? args.get("z").getAsInt() : player.getBlockZ());
                yield new Run(baritone.getExploreProcess()::isActive, () -> "stopped", undo);
            }
            case "farm" -> {
                baritone.getFarmProcess().farm(args.has("range") ? args.get("range").getAsInt() : 32);
                yield new Run(baritone.getFarmProcess()::isActive, () -> "stopped", undo);
            }
            default -> throw new IllegalArgumentException("Unknown Baritone task: " + op);
        };
    }

    public boolean command(String command) {
        return baritone.getCommandManager().execute(command);
    }

    public int messageCount() {
        return messageCount;
    }

    /** What Baritone said since messageCount had the given value. */
    public JsonArray messagesSince(int count) {
        JsonArray out = new JsonArray();
        messages.stream().skip(Math.max(0, messages.size() - (messageCount - count))).forEach(m -> out.add(m.length() > 200 ? m.substring(0, 200) + "…" : m));
        return out;
    }

    public JsonObject status() {
        JsonObject out = new JsonObject();
        out.addProperty("active", isBusy());
        baritone.getPathingControlManager().mostRecentInControl().ifPresent(process -> {
            String name = process.displayName();
            out.addProperty("process", name.length() > 200 ? name.substring(0, 200) + "…" : name);
        });
        out.addProperty("pathing", baritone.getPathingBehavior().isPathing());
        if (baritone.getPathingBehavior().getGoal() != null && !(isBusy() && baritone.getMineProcess().isActive())) {
            out.addProperty("goal", baritone.getPathingBehavior().getGoal().toString());
        }
        baritone.getPathingBehavior().estimatedTicksToGoal().ifPresent(ticks -> out.addProperty("etaSeconds", Math.round(ticks / 20)));
        out.add("lastMessages", messagesSince(messageCount - 5));
        return out;
    }

    private static int carried(LocalPlayer player, BlockOptionalMetaLookup wanted) {
        return player.getInventory().getNonEquipmentItems().stream().filter(wanted::has).mapToInt(ItemStack::getCount).sum();
    }

    private static <T> void override(List<Runnable> undo, Settings.Setting<T> setting, T value) {
        T old = setting.value;
        setting.value = value;
        undo.add(() -> setting.value = old);
    }

    /** Waits for a Baritone process to end, then puts the settings back. */
    private final class Run implements ClientTask {
        private final BooleanSupplier active;
        private final Supplier<String> outcome;
        private final List<Runnable> undo;
        private final int firstMessage = messageCount;
        private boolean ended;

        Run(BooleanSupplier active, Supplier<String> outcome, List<Runnable> undo) {
            this.active = active;
            this.outcome = outcome;
            this.undo = undo;
        }

        @Override
        public JsonObject tick(Minecraft client, LocalPlayer player, MoveKeys keys) {
            if (active.getAsBoolean()) return null;
            ended = true;
            JsonObject out = ClientTask.end(outcome.get());
            JsonArray said = messagesSince(firstMessage);
            if (!said.isEmpty()) out.add("baritoneSaid", said);
            return out;
        }

        @Override
        public void close(Minecraft client) {
            if (!ended) cancel();
            undo.forEach(Runnable::run);
        }

        @Override
        public boolean usesKeys() {
            return false;
        }
    }

    private final class Pause implements IBaritoneProcess {
        @Override
        public boolean isActive() {
            return paused;
        }

        @Override
        public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
            baritone.getInputOverrideHandler().clearAllKeys();
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        @Override
        public boolean isTemporary() {
            return true;
        }

        @Override
        public void onLostControl() {}

        @Override
        public double priority() {
            return 100;
        }

        @Override
        public String displayName0() {
            return "agy reflex";
        }
    }
}
