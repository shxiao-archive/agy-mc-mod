package com.agy.mc.client;

import com.agy.mc.client.control.ActionPack;
import com.agy.mc.client.control.MoveKeys;
import com.agy.mc.client.control.Navigator;
import com.agy.mc.client.reflex.ReflexEngine;
import com.agy.mc.network.TerminalPayloads;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;

/** Decides, tick by tick, what gets to move the player: reflexes first, then paths, tasks and single actions. */
public final class ClientPlayerController {
    static final ReflexEngine REFLEXES = new ReflexEngine();
    private static final Navigator NAVIGATOR = new Navigator();
    private static final ActionPack ACTIONS = new ActionPack();
    private static boolean keysApplied = false;

    private ClientPlayerController() {}

    public static void handleControl(Minecraft client, TerminalPayloads.PlayerControlPayload payload) {
        LocalPlayer player = client.player;
        if (player == null) {
            stopAll(client);
            return;
        }
        switch (payload.mode()) {
            case "look" -> {
                player.setYRot(payload.yaw());
                player.setXRot(Mth.clamp(payload.pitch(), -90.0f, 90.0f));
                player.setYHeadRot(payload.yaw());
            }
            case "move", "walk_to" -> {
                takeOver(client);
                NAVIGATOR.control(player, payload);
            }
            default -> stopAll(client);
        }
    }

    public static void handlePath(Minecraft client, TerminalPayloads.PlayerPathPayload payload) {
        takeOver(client);
        if (client.player != null) NAVIGATOR.path(client.player, payload);
    }

    public static void handleAction(Minecraft client, TerminalPayloads.PlayerActionPayload payload) {
        LocalPlayer player = client.player;
        if (player == null || "all".equalsIgnoreCase(payload.action())) {
            stopAll(client);
        } else if (!"follow".equalsIgnoreCase(payload.action())) {
            ACTIONS.handle(client, payload);
        } else {
            takeOver(client);
            if (!"stop".equalsIgnoreCase(payload.trigger())) NAVIGATOR.follow(player, payload);
        }
    }

    public static void tick(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null || client.level == null) {
            if (keysApplied || ACTIONS.isActive()) stopAll(client);
            return;
        }

        MoveKeys keys = new MoveKeys();
        boolean aiInControl = NAVIGATOR.isActive() || ACTIONS.isActive() || ClientAgent.isBusy();
        boolean drives = REFLEXES.tick(client, player, keys, aiInControl, ClientAgent.isFighting(), ACTIONS.isUsing());
        ClientAgent.setPaused(drives);
        if (!drives) {
            drives = NAVIGATOR.isActive();
            NAVIGATOR.tick(client, player, keys);
            drives |= ClientAgent.tick(client, player, keys);
            ACTIONS.tick(client, player, keys);
        }

        if (drives || keys.any()) {
            keys.apply(client.options);
            keysApplied = true;
            if (keys.sprint && keys.forward && !keys.sneak) {
                player.setSprinting(true);
            }
        } else if (keysApplied) {
            releaseKeys(client);
        }
    }

    /** Whether one of us is breaking a block, which the game must then not abort. */
    public static boolean isDigging() {
        return ACTIONS.isDigging() || ClientAgent.isDigging();
    }

    static boolean isMoving() {
        return NAVIGATOR.isActive();
    }

    private static void takeOver(Minecraft client) {
        ClientAgent.endTask(client, "replaced");
        stopMovement(client);
    }

    static void stopMovement(Minecraft client) {
        NAVIGATOR.stop();
        releaseKeys(client);
    }

    public static void stopAll(Minecraft client) {
        ClientAgent.cancelAll(client);
        ACTIONS.stop(client);
        stopMovement(client);
    }

    /** Leaving a server ends everything and brings back the default reflexes. */
    public static void onDisconnect(Minecraft client) {
        ClientAgent.reset(client);
        stopAll(client);
        REFLEXES.reset(client);
    }

    private static void releaseKeys(Minecraft client) {
        if (keysApplied && client.options != null) new MoveKeys().apply(client.options);
        keysApplied = false;
    }
}
