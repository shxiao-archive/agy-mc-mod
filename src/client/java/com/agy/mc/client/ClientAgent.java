package com.agy.mc.client;

import com.agy.mc.AgyTerminalMod;
import com.agy.mc.client.unionclef.UnionClef;
import com.agy.mc.client.unionclef.UnionClefLink;
import com.agy.mc.client.vision.PovCapture;
import com.agy.mc.protocol.AgentPayloads.AgentImagePart;
import com.agy.mc.protocol.AgentPayloads.AgentRequest;
import com.agy.mc.protocol.AgentPayloads.AgentResponse;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.stream.Stream;

/** Carries out the server's requests. One long task runs at a time; a new one ends the old one. */
public final class ClientAgent {
    private static final AiLease LEASE = new AiLease();
    private static ClientTask task;
    private static int taskId;
    private static String taskName = "";
    private static int ticksLeft;

    private ClientAgent() {}

    /** Whether keys are being pressed by the AI right now and not by the player. */
    public static boolean isSteering() {
        return task != null || UnionClefLink.isWorking();
    }

    /** Whether the AI goes on although this screen is open. Not with a chest or crafting table, because there it uses the screen itself. */
    public static boolean worksBehind(Screen screen) {
        return screen != null && !(screen instanceof AbstractContainerScreen) && isSteering();
    }

    static void handle(Minecraft client, AgentRequest request) {
        try {
            if (client.player == null) throw new IllegalStateException("The player is not in the world.");
            run(client, request.id(), request.op(), JsonParser.parseString(request.json()).getAsJsonObject());
        } catch (RuntimeException | LinkageError e) {
            AgyTerminalMod.LOGGER.warn("Request {} failed", request.op(), e);
            fail(request.id(), e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static void run(Minecraft client, int id, String op, JsonObject args) {
        switch (op) {
            case "status" -> answer(id, status(client));
            case "lease" -> { // nobody waits for an answer
                int ticks = args.get("ticks").getAsInt();
                if (args.get("shorten").getAsBoolean()) LEASE.shorten(ticks);
                else LEASE.set(ticks);
            }
            case "stop" -> {
                stopAll(client);
                answer(id, ClientTask.end("stopped"));
            }
            case "capture" -> capture(client, id, args.get("maxWidth").getAsInt());
            case "hold" -> start(client, id, op, new HoldKeys(args), Integer.MAX_VALUE);
            case "walk", "break", "attack", "command" -> {
                UnionClef unionClef = UnionClefLink.get();
                if (unionClef == null) {
                    fail(id, "no_unionclef");
                    return;
                }
                endTask(client, "replaced"); // before the start, so that the old task's settings are back first
                start(client, id, op, unionClef.start(client, op, args), args.get("maxTicks").getAsInt());
            }
            default -> fail(id, "This client does not know the request '" + op + "'. Update agy-terminal.");
        }
    }

    private static void start(Minecraft client, int id, String op, ClientTask next, int maxTicks) {
        endTask(client, "replaced");
        task = next;
        taskId = id;
        taskName = op;
        ticksLeft = maxTicks;
    }

    /** Ends the running task, if any, and tells the server why. */
    private static void endTask(Minecraft client, String reason) {
        if (task != null) finish(client, ClientTask.end(reason));
    }

    private static void finish(Minecraft client, JsonObject answer) {
        ClientTask ended = task;
        task = null;
        ended.close(client);
        answer(taskId, answer);
    }

    /** Stops everything, also what the player told UnionClef to do by themselves. */
    private static void stopAll(Minecraft client) {
        endTask(client, "cancelled");
        if (UnionClefLink.get() != null) UnionClefLink.get().stop();
    }

    static void tick(Minecraft client) {
        UnionClef unionClef = UnionClefLink.get();
        if (unionClef != null) unionClef.secure(); // on the title screen too
        LocalPlayer player = client.player;
        if (player == null || client.level == null) return;
        AgyTerminalScreen.restore(client);
        if (!player.isAlive()) {
            LEASE.clear();
            if (task != null) stopAll(client); // or UnionClef would respawn and go on
        }
        LEASE.tick(isHumanActing(client), unionClef != null && unionClef.isDefending());
        if (task != null) {
            JsonObject answer = ticksLeft-- <= 0 ? ClientTask.end("timeout") : task.tick(client, player);
            if (answer != null) finish(client, answer);
        }
        if (unionClef != null) {
            unionClef.guard(LEASE.isActive() && (task == null || task instanceof HoldKeys) && !player.isCreative() && !player.isSpectator());
        }
    }

    /** After leaving a server nobody waits for answers any more. */
    static void onDisconnect(Minecraft client) {
        stopAll(client);
        LEASE.clear();
    }

    /** Asks the keyboard and mouse themselves, because UnionClef presses the same keys. Typing in a screen does not count. */
    private static boolean isHumanActing(Minecraft client) {
        if (client.gui.screen() != null) return false;
        Options o = client.options;
        return client.mouseHandler.isLeftPressed() || client.mouseHandler.isRightPressed()
                || Stream.of(o.keyUp, o.keyDown, o.keyLeft, o.keyRight, o.keyJump).anyMatch(key -> isHeld(client, key));
    }

    // shortcut: movement keys bound to extra mouse buttons are not noticed, ask GLFW for those too if somebody plays like that
    private static boolean isHeld(Minecraft client, KeyMapping mapping) {
        InputConstants.Key key = KeyMappingHelper.getBoundKeyOf(mapping);
        return key.getType() == InputConstants.Type.KEYSYM && key.getValue() != InputConstants.UNKNOWN.getValue()
                && InputConstants.isKeyDown(client.getWindow(), key.getValue());
    }

    private static JsonObject status(Minecraft client) {
        JsonObject out = new JsonObject();
        out.addProperty("agyTerminal", AgyTerminalMod.version());
        out.addProperty("task", task == null ? "none" : taskName);
        UnionClef unionClef = UnionClefLink.get();
        if (unionClef != null) {
            out.addProperty("selfDefense", LEASE.isActive() ? "on" : LEASE.humanPlays() ? "off, the player is playing" : "off");
            out.add("unionclef", unionClef.status());
        } else {
            out.addProperty("unionclef", UnionClefLink.missing());
        }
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
