package com.agy.mc.game;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ResourceNamesTest {

    @Test
    void understandsWhatPeopleCallThings() {
        assertEquals(List.of("#logs"), ResourceNames.candidates("Wood"));
        assertEquals(List.of("stone", "cobblestone"), ResourceNames.candidates("minecraft:cobblestone"));
        for (String name : List.of("raw_iron", "iron_ingot", "iron", "minecraft:iron_ore", "Deepslate Iron Ore")) {
            List<String> blocks = ResourceNames.candidates(name);
            assertTrue(blocks.containsAll(List.of("iron_ore", "deepslate_iron_ore")), name + " -> " + blocks);
        }
        assertEquals("diamond", ResourceNames.candidates("diamond").getFirst());
        assertEquals(List.of("#minecraft:logs"), ResourceNames.candidates("#minecraft:logs"));
        assertEquals(List.of("othermod:tin_ore"), ResourceNames.candidates("othermod:tin_ore"));
    }
}
