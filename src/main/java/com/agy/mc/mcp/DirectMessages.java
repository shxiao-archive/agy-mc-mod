package com.agy.mc.mcp;

import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Overhears what the server tells a player. Mods such as WorldEdit answer the player and not the source of the command. */
public final class DirectMessages {
    /** Close it to stop listening. */
    public record Listener(UUID player, Consumer<Component> heard) implements AutoCloseable {
        @Override
        public void close() {
            LISTENERS.remove(this);
        }
    }

    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private DirectMessages() {}

    /** @param heard may be called from any thread */
    public static Listener listen(UUID player, Consumer<Component> heard) {
        Listener listener = new Listener(player, heard);
        LISTENERS.add(listener);
        return listener;
    }

    public static void onMessage(UUID player, Component message) {
        for (Listener listener : LISTENERS) {
            if (listener.player().equals(player)) listener.heard().accept(message);
        }
    }
}
