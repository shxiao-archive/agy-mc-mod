package com.agy.mc.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * What a player's agent still knows in its next session: named places and what was in containers. UnionClef forgets the
 * containers when the player leaves, and Baritone keeps its waypoints on the player's own computer. One JSON file per player
 * inside the world folder, so it belongs to that world and is in its backups. Use on the server thread.
 */
public final class WorldMemory {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public record Waypoint(String name, String note, String dimension, int x, int y, int z, long savedAt) {}

    /** @param items how many of each item, by ID */
    public record Container(String block, String dimension, int x, int y, int z, Map<String, Integer> items, long freeSlots, long seenAt) {}

    public static final class Notes {
        /** By name in lower case. */
        public Map<String, Waypoint> waypoints = new TreeMap<>();
        /** By place. */
        public Map<String, Container> containers = new TreeMap<>();
    }

    private final Path folder;

    public WorldMemory(Path folder) {
        this.folder = folder;
    }

    private Path file(UUID player) {
        return folder.resolve(player + ".json");
    }

    /** Reads the file each time, so that there is nothing to keep in step and it can be edited by hand. */
    public Notes read(UUID player) {
        Path file = file(player);
        if (!Files.exists(file)) return new Notes();
        try {
            Notes notes = GSON.fromJson(Files.readString(file), Notes.class);
            if (notes == null || notes.waypoints == null || notes.containers == null) throw new JsonParseException("it is incomplete");
            return notes;
        } catch (IOException | JsonParseException e) { // never start over: the next write would delete everything
            throw new IllegalStateException("The memory file " + file + " cannot be read and was left unchanged: " + e.getMessage(), e);
        }
    }

    public void write(UUID player, Notes notes) {
        Path file = file(player);
        try {
            Files.createDirectories(folder);
            Path half = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(half, GSON.toJson(notes));
            Files.move(half, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("Could not save the memory file " + file + ": " + e.getMessage(), e);
        }
    }
}
