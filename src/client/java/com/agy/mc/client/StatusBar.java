package com.agy.mc.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.LerpingBossEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundBossEventPacket;
import net.minecraft.world.BossEvent;

import java.util.UUID;

/**
 * Tells the player what the AI is doing with them, without opening the terminal. A boss bar that only this client knows of:
 * the action bar would fight with the messages of the game and of data packs, boss bars just stack.
 */
final class StatusBar {
    private static final UUID ID = UUID.fromString("61677974-6572-4d69-8e61-6c7374617475");
    private static boolean shown;

    private StatusBar() {}

    static void show(Minecraft client, String text, float progress, BossEvent.BossBarColor color) {
        Component name = Component.literal(client.font.plainSubstrByWidth(text, client.getWindow().getGuiScaledWidth() - 20));
        client.gui.hud.getBossOverlay().update(ClientboundBossEventPacket.createAddPacket( // replaces the last one in place
                new LerpingBossEvent(ID, name, progress, color, BossEvent.BossBarOverlay.PROGRESS, false, false, false)));
        shown = true;
    }

    static void hide(Minecraft client) {
        if (shown) client.gui.hud.getBossOverlay().update(ClientboundBossEventPacket.createRemovePacket(ID));
        shown = false;
    }
}
