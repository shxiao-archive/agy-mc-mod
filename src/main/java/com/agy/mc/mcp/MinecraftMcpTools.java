package com.agy.mc.mcp;

import com.agy.mc.AgyTerminalMod;
import com.agy.mc.agent.RunningCalls;
import com.agy.mc.mcp.tools.CommandTools;
import com.agy.mc.mcp.tools.InteractionTools;
import com.agy.mc.mcp.tools.InventoryTools;
import com.agy.mc.mcp.tools.MemoryTools;
import com.agy.mc.mcp.tools.NavigationTools;
import com.agy.mc.mcp.tools.ToolEnv;
import com.agy.mc.mcp.tools.ToolSet;
import com.agy.mc.mcp.tools.UnionClefTools;
import com.agy.mc.mcp.tools.VisionTools;
import com.agy.mc.mcp.tools.WorldTools;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Every MCP tool the mod offers, from seeing over acting to building. */
public class MinecraftMcpTools implements MinecraftMcpServer.ToolHandler {
    private final Map<String, McpTool> tools = new LinkedHashMap<>();
    private final CallGuard guard;

    public MinecraftMcpTools(ToolEnv env) {
        guard = new CallGuard(env);
        NavigationTools navigation = new NavigationTools(env);
        List<ToolSet> sets = List.of(new VisionTools(env), new UnionClefTools(env), navigation, new InteractionTools(env, navigation),
                new InventoryTools(env, navigation), new MemoryTools(env), new WorldTools(env), new CommandTools(env));
        for (ToolSet set : sets) {
            for (McpTool tool : set.tools()) {
                if (tools.put(tool.name(), tool) != null) {
                    throw new IllegalStateException("Two tools are named " + tool.name());
                }
            }
        }
    }

    public int size() {
        return tools.size();
    }

    @Override
    public JsonArray listTools() {
        JsonArray list = new JsonArray();
        for (McpTool tool : tools.values()) {
            JsonObject t = new JsonObject();
            t.addProperty("name", tool.name());
            t.addProperty("description", tool.description());
            t.add("inputSchema", tool.inputSchema());
            list.add(t);
        }
        return list;
    }

    @Override
    public ToolCallResult callTool(String name, JsonObject args, String caller) {
        McpTool tool = tools.get(name);
        if (tool == null) {
            return ToolCallResult.error("Unknown tool: " + name);
        }
        try {
            return ScopedValue.where(ServerThread.CALLER, caller).call(() -> guard.around(name, args, caller, () -> run(tool, args)));
        } catch (IllegalStateException e) {
            return ToolCallResult.error(e.getMessage()); // the server was too busy to start
        }
    }

    private static ToolCallResult run(McpTool tool, JsonObject args) {
        try {
            return tool.handler().apply(args);
        } catch (RunningCalls.Interrupted e) {
            return ToolCallResult.error("{\"status\":\"stopped before it was done\"}");
        } catch (IllegalArgumentException e) {
            return ToolCallResult.error(e.getMessage());
        } catch (Exception e) {
            AgyTerminalMod.LOGGER.warn("MCP tool {} failed", tool.name(), e);
            return ToolCallResult.error("Tool execution failed: " + e.getMessage());
        }
    }
}
