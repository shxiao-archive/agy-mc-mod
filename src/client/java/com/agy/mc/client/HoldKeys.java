package com.agy.mc.client;

import com.google.gson.JsonObject;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.player.LocalPlayer;

import java.util.Map;

/**
 * Holds movement keys or the right mouse button for a while. Carpet cannot do either for a real player: the player's own
 * game decides where they walk, and lets go of an item that the server started to use.
 */
final class HoldKeys implements ClientTask {
    private final JsonObject wanted;
    private int ticksLeft;

    HoldKeys(JsonObject args) {
        wanted = args;
        ticksLeft = args.get("ticks").getAsInt();
    }

    @Override
    public JsonObject tick(Minecraft client, LocalPlayer player) {
        if (ticksLeft-- <= 0) return ClientTask.end("done");
        press(client, true); // every tick, because opening a screen lets go of all keys
        return null;
    }

    @Override
    public void close(Minecraft client) {
        press(client, false);
        if (isWanted("use") && client.player != null && client.player.isUsingItem()) client.gameMode.releaseUsingItem(client.player);
    }

    private boolean isWanted(String key) {
        return wanted.has(key) && wanted.get(key).getAsBoolean();
    }

    private void press(Minecraft client, boolean down) {
        Options o = client.options;
        Map<String, KeyMapping> keys = Map.of("forward", o.keyUp, "backward", o.keyDown, "left", o.keyLeft, "right", o.keyRight,
                "jump", o.keyJump, "sneak", o.keyShift, "sprint", o.keySprint, "use", o.keyUse);
        keys.forEach((name, key) -> {
            if (isWanted(name)) key.setDown(down);
        });
    }
}
