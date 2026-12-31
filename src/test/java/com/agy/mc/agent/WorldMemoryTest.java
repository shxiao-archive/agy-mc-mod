package com.agy.mc.agent;

import com.agy.mc.agent.WorldMemory.Container;
import com.agy.mc.agent.WorldMemory.Notes;
import com.agy.mc.agent.WorldMemory.Waypoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WorldMemoryTest {
    private final UUID alice = UUID.randomUUID();

    @TempDir
    Path folder;

    @Test
    void notesOutliveTheSessionAndArePerPlayer() throws Exception {
        WorldMemory memory = new WorldMemory(folder.resolve("agy-terminal"));
        assertTrue(memory.read(alice).waypoints.isEmpty());
        Notes notes = new Notes();
        Waypoint home = new Waypoint("家 Home", "bed & \"chests\"", "minecraft:overworld", 1, -60, 3, 42);
        Container chest = new Container("minecraft:chest", "minecraft:overworld", 5, 6, 7, Map.of("minecraft:diamond", 5), 26, 43);
        notes.waypoints.put("家 home", home);
        notes.containers.put("minecraft:overworld 5 6 7", chest);
        memory.write(alice, notes);

        Notes later = new WorldMemory(folder.resolve("agy-terminal")).read(alice);
        assertEquals(home, later.waypoints.get("家 home"));
        assertEquals(chest, later.containers.get("minecraft:overworld 5 6 7"));
        assertTrue(memory.read(UUID.randomUUID()).waypoints.isEmpty());
        try (var files = Files.list(folder.resolve("agy-terminal"))) {
            assertEquals(1, files.count(), "no half-written file stays behind");
        }
    }

    @Test
    void aBrokenFileIsNeverReplaced() throws Exception {
        Path file = folder.resolve(alice + ".json");
        for (String broken : List.of("{\"waypoints\": {", "", "{\"waypoints\": null}", "[]")) {
            Files.writeString(file, broken);
            assertThrows(IllegalStateException.class, () -> new WorldMemory(folder).read(alice), broken);
            assertEquals(broken, Files.readString(file));
        }
    }
}
