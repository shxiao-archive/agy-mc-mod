package com.agy.mc.mcp;

import com.google.gson.JsonObject;

import java.util.function.Function;

/** One MCP tool: what the model sees and the code that runs, kept together. Handlers run off the server thread. */
public record McpTool(String name, String description, JsonObject inputSchema, Function<JsonObject, ToolCallResult> handler) {}
