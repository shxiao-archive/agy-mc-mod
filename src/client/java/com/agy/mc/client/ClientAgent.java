package com.agy.mc.client;

import com.agy.mc.AgyTerminalMod;
import com.agy.mc.client.baritone.BaritoneLink;
import com.agy.mc.client.baritone.BaritoneMotor;
import com.agy.mc.client.control.ClientTask;
import com.agy.mc.client.control.DigTask;
import com.agy.mc.client.control.MoveKeys;
import com.agy.mc.client.reflex.CombatTask;
import com.agy.mc.client.vision.PovCapture;
import com.agy.mc.protocol.AgentPayloads.AgentImagePart;
import com.agy.mc.protocol.AgentPayloads.AgentRequest;
import com.agy.mc.protocol.AgentPayloads.AgentResponse;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.ArrayList;
import java.util.List;

/** Carries out the server's requests. One long task runs at a time; a new one ends the old one. */
public final class ClientAgent {
    /** Baritone writes its answer to a command a moment later. */
    private static final int COMMAND_ANSWER_TICKS = 10;
    private static final int MAX_DIG_TICKS = 20 * 28;

    private record Command(int id, int firstMessage, boolean known, int[] ticksLeft) {}

    private static ClientTask task;
    private static int taskId;
    private static String taskName = "";
    private static int ticksLeft; // negative: no limit
    private static final List<Command> COMMANDS = new ArrayList<>();

    private ClientAgent() {}

    static void handle(Minecraft client, AgentRequest request) {
        try {
            if (client.player == null) throw new IllegalStateException("The player is not in the world.");
            run(client, client.player, request.id(), request.op(), JsonParser.parseString(request.json()).getAsJsonObject());
        } catch (RuntimeException | LinkageError e) {
            AgyTerminalMod.LOGGER.warn("Request {} failed", request.op(), e);
            fail(request.id(), e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static void run(Minecraft client, LocalPlayer player, int id, String op, JsonObject args) {
        switch (op) {
            case "status" -> answer(id, status(client));
            case "reflex" -> {
                ClientPlayerController.REFLEXES.configure(ClientPlayerController.REFLEXES.config().with(args));
                answer(id, ClientPlayerController.REFLEXES.config().toJson());
            }
            case "capture" -> capture(client, id, args.get("maxWidth").getAsInt());
            case "dig" -> start(client, id, op, new DigTask(new BlockPos(args.get("x").getAsInt(), args.get("y").getAsInt(), args.get("z").getAsInt())), MAX_DIG_TICKS);
            case "combat" -> start(client, id, op, new CombatTask(args.get("entityId").getAsInt(), args.get("retreatHealth").getAsDouble()),
                    args.get("maxTicks").getAsInt());
            case "goto", "mine", "explore", "farm", "follow" -> {
                BaritoneMotor motor = BaritoneLink.get();
                if (motor == null) {
                    fail(id, "no_baritone");
                    return;
                }
                endTask(client, "replaced"); // before the start, so that the old task's settings are back first
                start(client, id, op, motor.start(player, op, args), args.has("maxTicks") ? args.get("maxTicks").getAsInt() : -1);
            }
            case "baritone_command" -> {
                BaritoneMotor motor = BaritoneLink.get();
                if (motor == null) {
                    fail(id, "no_baritone");
                    return;
                }
                int firstMessage = motor.messageCount();
                String command = args.get("command").getAsString().trim().replaceFirst("^#", "");
                COMMANDS.add(new Command(id, firstMessage, motor.command(command), new int[]{COMMAND_ANSWER_TICKS}));
            }
            default -> fail(id, "This client does not know the request '" + op + "'. Update agy-terminal.");
        }
    }

    private static void start(Minecraft client, int id, String op, ClientTask next, int maxTicks) {
        endTask(client, "replaced");
        ClientPlayerController.stopMovement(client);
        task = next;
        taskId = id;
        taskName = op;
        ticksLeft = maxTicks;
    }

    /** Ends the running task, if any, and tells the server why. */
    static void endTask(Minecraft client, String reason) {
        if (task != null) finish(client, ClientTask.end(reason));
    }

    private static void finish(Minecraft client, JsonObject answer) {
        ClientTask ended = task;
        task = null;
        taskName = "";
        ended.close(client);
        answer(taskId, answer);
    }

    /** Stops everything, also what the player told Baritone to do by themselves. */
    static void cancelAll(Minecraft client) {
        endTask(client, "cancelled");
        BaritoneMotor motor = BaritoneLink.getIfUsed();
        if (motor != null && motor.isBusy()) motor.cancel();
    }

    static boolean isBusy() {
        BaritoneMotor motor = BaritoneLink.getIfUsed();
        return task != null || motor != null && motor.isBusy();
    }

    static boolean isFighting() {
        return task instanceof CombatTask;
    }

    static boolean isDigging() {
        return task instanceof DigTask;
    }

    /** @return whether a task steers through the movement keys */
    static boolean tick(Minecraft client, LocalPlayer player, MoveKeys keys) {
        COMMANDS.removeIf(command -> {
            if (--command.ticksLeft()[0] > 0) return false;
            JsonObject out = new JsonObject();
            out.addProperty("knownCommand", command.known());
            out.add("output", BaritoneLink.get().messagesSince(command.firstMessage()));
            answer(command.id(), out);
            return true;
        });
        if (task == null) return false;
        boolean usesKeys = task.usesKeys();
        if (ticksLeft == 0) {
            endTask(client, "timeout");
            return usesKeys;
        }
        ticksLeft--;
        JsonObject answer = task.tick(client, player, keys);
        if (answer != null) finish(client, answer);
        return usesKeys;
    }

    static void setPaused(boolean paused) {
        BaritoneMotor motor = BaritoneLink.getIfUsed();
        if (motor != null) motor.setPaused(paused);
    }

    /** After leaving a server nobody waits for answers any more. */
    static void reset(Minecraft client) {
        if (task != null) {
            ClientTask ended = task;
            task = null;
            taskName = "";
            ended.close(client);
        }
        COMMANDS.clear();
    }

    private static JsonObject status(Minecraft client) {
        JsonObject out = new JsonObject();
        BaritoneMotor motor = BaritoneLink.get();
        out.addProperty("engine", motor == null ? "built-in" : "baritone " + BaritoneLink.version());
        out.addProperty("task", task != null ? taskName : ClientPlayerController.isMoving() ? "walking" : "none");
        out.add("reflexes", ClientPlayerController.REFLEXES.config().toJson());
        if (!ClientPlayerController.REFLEXES.doing().isEmpty()) out.addProperty("reflexNow", ClientPlayerController.REFLEXES.doing());
        if (motor != null) out.add("baritone", motor.status());
        out.addProperty("screenOpen", client.gui.screen() != null);
        return out;
    }

    private static void capture(Minecraft client, int id, int maxWidth) {
        JsonObject about = new JsonObject();
        HitResult hit = client.hitResult;
        if (hit instanceof EntityHitResult entity) {
            about.addProperty("crosshair", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getEntity().getType()).toString());
        } else if (hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK) {
            about.addProperty("crosshair", BuiltInRegistries.BLOCK.getKey(client.level.getBlockState(block.getBlockPos()).getBlock())
                    + " at " + block.getBlockPos().toShortString());
        } else {
            about.addProperty("crosshair", "nothing in reach");
        }
        about.addProperty("fov", client.options.fov().get());
        if (!client.options.getCameraType().isFirstPerson()) about.addProperty("camera", "third person");
        PovCapture.request(maxWidth, (jpeg, error, width, height) -> client.execute(() -> {
            if (error != null) {
                fail(id, error);
                return;
            }
            about.addProperty("width", width);
            about.addProperty("height", height);
            if (client.getConnection() != null) AgentImagePart.split(id, jpeg).forEach(ClientPlayNetworking::send);
            answer(id, about);
        }));
    }

    private static void fail(int id, String error) {
        JsonObject out = new JsonObject();
        out.addProperty("error", error);
        answer(id, out);
    }

    private static void answer(int id, JsonObject answer) {
        if (ClientPlayNetworking.canSend(AgentResponse.TYPE)) {
            ClientPlayNetworking.send(new AgentResponse(id, answer.toString()));
        }
    }
}
