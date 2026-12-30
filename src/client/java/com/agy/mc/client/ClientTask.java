package com.agy.mc.client;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

/** Something that takes several ticks and ends with one answer to the server. */
public interface ClientTask {
    /** @return null while it goes on, else the answer; its "reason" says why the task ended */
    JsonObject tick(Minecraft client, LocalPlayer player);

    /** Clean up; called once, however the task ends. */
    void close(Minecraft client);

    static JsonObject end(String reason) {
        JsonObject out = new JsonObject();
        out.addProperty("reason", reason);
        return out;
    }
}
