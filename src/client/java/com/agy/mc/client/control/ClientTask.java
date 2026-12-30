package com.agy.mc.client.control;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

/** Something that takes several ticks and ends with one answer to the server. */
public interface ClientTask {
    /** @return null while it goes on, else the answer; its "reason" says why the task ended */
    JsonObject tick(Minecraft client, LocalPlayer player, MoveKeys keys);

    /** Clean up; called once, however the task ends. */
    default void close(Minecraft client) {}

    /** Whether the task steers through MoveKeys. Baritone has its own input. */
    default boolean usesKeys() {
        return true;
    }

    static JsonObject end(String reason) {
        JsonObject out = new JsonObject();
        out.addProperty("reason", reason);
        return out;
    }
}
