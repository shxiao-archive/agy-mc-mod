package com.agy.mc.mcp;

import com.agy.mc.config.AgyConfig;
import com.agy.mc.mcp.tools.ToolEnv;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

class ToolRegistryTest {
    /** Prompts, notes and MCP settings of players refer to these names. */
    private static final Set<String> TOOLS = Set.of(
            "get_situational_state", "capture_pov", "get_recent_events", "watch_events", "get_player_info",
            "unionclef_command", "unionclef_status", "mine_block", "attack_entity",
            "walk_to", "move_player", "stop_player_control", "look_at", "teleport_player", "mount_entity", "dismount", "use_item", "interact_entity",
            "manage_container", "manage_waypoints", "find_stored_items", "select_hotbar_slot", "move_inventory_item", "swap_hands", "drop_item",
            "get_server_status", "get_block_at", "get_blocks_in_area", "get_nearby_entities", "find_blocks", "set_block", "list_schematics",
            "run_command", "send_chat_message", "send_title", "give_item");

    private final MinecraftMcpTools tools = new MinecraftMcpTools(new ToolEnv(null, new AgyConfig(), null, null, null, null, null));

    @Test
    void offersExactlyTheDocumentedTools() {
        Set<String> names = new HashSet<>();
        for (JsonElement tool : tools.listTools()) {
            names.add(tool.getAsJsonObject().get("name").getAsString());
        }
        assertEquals(new TreeSet<>(TOOLS), new TreeSet<>(names));
        assertEquals(tools.size(), names.size());
        assertTrue(names.containsAll(CallGuard.INTERRUPTIBLE), CallGuard.INTERRUPTIBLE.toString());
    }

    /** They tell the model which tools to use, so a tool that is gone must not stay in them. */
    @Test
    void ruleTextsNameNoToolThatIsGone() throws Exception {
        for (String file : List.of("scripts/minecraft-playbook.md",
                "src/main/java/com/agy/mc/mcp/MinecraftMcpServer.java")) {
            String text = Files.readString(Path.of(file));
            for (String gone : List.of("collect_resource", "craft_item", "smelt_item", "engage_combat", "eat_food", "player_action", "follow_entity",
                    "configure_reflexes", "fill_blocks", "build_structure", "undo_last_build", "baritone_")) {
                assertFalse(text.contains(gone), file + " still mentions " + gone);
            }
        }
    }

    /** Everything in the playbook that looks like a tool or a parameter is one. */
    @Test
    void thePlaybookNamesOnlyWhatExists() throws Exception {
        Set<String> known = new HashSet<>(Set.of("player_stop")); // an event
        for (JsonElement element : tools.listTools()) {
            known.add(element.getAsJsonObject().get("name").getAsString());
            known.addAll(element.getAsJsonObject().getAsJsonObject("inputSchema").getAsJsonObject("properties").keySet());
        }
        var words = java.util.regex.Pattern.compile("`([a-z]+(?:_[a-z]+)+|[a-z]+[A-Z][A-Za-z]+)`").matcher(Files.readString(Path.of("scripts/minecraft-playbook.md")));
        Set<String> unknown = new TreeSet<>(words.results().map(m -> m.group(1)).toList());
        unknown.removeAll(known);
        unknown.removeAll(Set.of("urgentAlerts", "minutesAgo")); // parts of results
        assertEquals(Set.of(), unknown);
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
}
