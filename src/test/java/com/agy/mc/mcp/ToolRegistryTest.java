package com.agy.mc.mcp;

import com.agy.mc.config.AgyConfig;
import com.agy.mc.mcp.tools.ToolEnv;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ToolRegistryTest {
    /** Prompts, notes and MCP settings of players refer to these names. */
    private static final List<String> TOOLS_OF_1_0_12 = List.of(
            "get_server_status", "get_player_info", "get_block_at", "get_blocks_in_area", "get_nearby_entities", "set_block",
            "fill_blocks", "build_structure", "undo_last_build", "run_command", "send_chat_message", "send_title", "teleport_player",
            "give_item", "walk_to", "move_player", "stop_player_control", "look_at", "select_hotbar_slot", "mine_block", "use_item",
            "attack_entity", "drop_item", "player_action", "follow_entity", "find_blocks", "eat_food", "swap_hands", "interact_entity",
            "mount_entity", "dismount", "move_inventory_item");
    private static final List<String> NEW_TOOLS = List.of("get_situational_state", "capture_pov", "get_recent_events", "watch_events",
            "collect_resource", "craft_item", "smelt_item", "engage_combat", "manage_container", "configure_reflexes",
            "baritone_goto", "baritone_mine", "baritone_explore", "baritone_farm", "baritone_command", "baritone_status", "baritone_cancel");

    private final MinecraftMcpTools tools = new MinecraftMcpTools(new ToolEnv(null, new AgyConfig(), null, null, null));

    @Test
    void offersEveryOldAndNewTool() {
        Set<String> names = new HashSet<>();
        for (JsonElement tool : tools.listTools()) {
            names.add(tool.getAsJsonObject().get("name").getAsString());
        }
        assertTrue(names.containsAll(TOOLS_OF_1_0_12), "missing: " + missing(TOOLS_OF_1_0_12, names));
        assertTrue(names.containsAll(NEW_TOOLS), "missing: " + missing(NEW_TOOLS, names));
        assertEquals(tools.size(), names.size());
    }

    @Test
    void schemasAreValidForModelApis() {
        for (JsonElement element : tools.listTools()) {
            JsonObject tool = element.getAsJsonObject();
            String name = tool.get("name").getAsString();
            assertTrue(name.matches("[a-z_]{1,64}"), name);
            assertTrue(tool.get("description").getAsString().length() > 20, name + " needs a description");
            JsonObject schema = tool.getAsJsonObject("inputSchema");
            assertEquals("object", schema.get("type").getAsString(), name);
            JsonObject properties = schema.getAsJsonObject("properties");
            assertNotNull(properties, name);
            for (String key : properties.keySet()) {
                checkType(name + "." + key, properties.getAsJsonObject(key));
            }
            if (schema.has("required")) {
                for (JsonElement key : schema.getAsJsonArray("required")) {
                    assertTrue(properties.has(key.getAsString()), name + " requires the unknown " + key);
                }
            }
        }
    }

    private static void checkType(String where, JsonObject property) {
        String type = property.get("type").getAsString();
        assertTrue(Set.of("string", "integer", "number", "boolean", "array", "object").contains(type), where + " is a " + type);
        if (type.equals("array")) {
            assertTrue(property.has("items"), where + " needs items"); // Gemini rejects the whole tool list without it
            checkType(where + "[]", property.getAsJsonObject("items"));
        }
        if (property.has("enum")) {
            JsonArray values = property.getAsJsonArray("enum");
            assertFalse(values.isEmpty(), where);
        }
    }

    @Test
    void anUnknownToolIsAnErrorAndNotACrash() {
        assertTrue(tools.callTool("launch_rockets", new JsonObject(), null).isError());
    }

    private static Set<String> missing(List<String> wanted, Set<String> names) {
        Set<String> missing = new HashSet<>(wanted);
        missing.removeAll(names);
        return missing;
    }
}
