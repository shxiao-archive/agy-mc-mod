package com.agy.mc.mcp;

import com.agy.mc.AgyTerminalMod;
import com.agy.mc.config.AgyConfig;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Embedded Streamable HTTP MCP server (JSON-RPC 2.0) built with JDK HttpServer.
 * Compatible with Antigravity CLI (`agy`) remote HTTP MCP transport.
 */
public class MinecraftMcpServer {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final String DEFAULT_PROTOCOL_VERSION = "2025-03-26";

    private final AgyConfig config;
    private final ToolHandler toolHandler;
    private HttpServer httpServer;
    private ExecutorService executor;
    private volatile int boundPort = -1;

    public interface ToolHandler {
        JsonArray listTools();
        /** @param caller name of the player whose terminal sent the call, or null if unknown */
        ToolCallResult callTool(String name, JsonObject arguments, String caller);
    }

    public MinecraftMcpServer(AgyConfig config, ToolHandler toolHandler) {
        this.config = config;
        this.toolHandler = toolHandler;
    }

    public synchronized void start() throws IOException {
        if (httpServer != null) {
            return;
        }
        httpServer = HttpServer.create(new InetSocketAddress(config.mcpHost, config.mcpPort), 32);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        httpServer.setExecutor(executor);
        httpServer.createContext("/mcp", this::handleMcp);
        httpServer.createContext("/health", this::handleHealth);
        httpServer.start();
        boundPort = httpServer.getAddress().getPort();
        AgyTerminalMod.LOGGER.info("Minecraft MCP server listening on http://{}:{}/mcp", config.mcpHost, boundPort);
    }

    public synchronized void stop() {
        if (httpServer != null) {
            httpServer.stop(1);
            httpServer = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        boundPort = -1;
    }

    public boolean isRunning() {
        return httpServer != null;
    }

    public int getBoundPort() {
        return boundPort;
    }

    public String getEndpointUrl() {
        int port = boundPort > 0 ? boundPort : config.mcpPort;
        return "http://" + config.mcpHost + ":" + port + "/mcp";
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        byte[] body = "{\"status\":\"ok\",\"server\":\"minecraft-fabric-mcp\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    private void handleMcp(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, Mcp-Session-Id, Accept");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "POST, GET, DELETE, OPTIONS");

        if ("OPTIONS".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }

        if (!isAuthorized(exchange)) {
            sendJson(exchange, 401, jsonRpcError(null, -32001, "Unauthorized: invalid or missing Bearer token"), null);
            return;
        }

        if ("DELETE".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }

        if ("GET".equalsIgnoreCase(method)) {
            // Streamable HTTP spec: return 405 if server does not offer an unsolicited GET SSE stream
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        if (!"POST".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        String rawBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (rawBody.isEmpty()) {
            sendJson(exchange, 400, jsonRpcError(null, -32700, "Empty JSON-RPC body"), null);
            return;
        }

        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(rawBody);
        } catch (Exception e) {
            sendJson(exchange, 400, jsonRpcError(null, -32700, "Parse error: " + e.getMessage()), null);
            return;
        }

        String sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
        String newSessionId = null;
        String callerHeader = exchange.getRequestHeaders().getFirst("X-Agy-Player");
        String caller = callerHeader == null || callerHeader.isBlank() ? null : callerHeader.trim();

        if (parsed.isJsonArray()) {
            JsonArray responses = new JsonArray();
            for (JsonElement el : parsed.getAsJsonArray()) {
                if (!el.isJsonObject()) continue;
                RpcOutcome outcome = dispatchRequest(el.getAsJsonObject(), caller);
                if (outcome.sessionId != null) newSessionId = outcome.sessionId;
                if (outcome.response != null) responses.add(outcome.response);
            }
            if (responses.isEmpty()) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
            } else {
                sendJson(exchange, 200, responses, newSessionId != null ? newSessionId : sessionId);
            }
        } else if (parsed.isJsonObject()) {
            RpcOutcome outcome = dispatchRequest(parsed.getAsJsonObject(), caller);
            if (outcome.response == null) {
                if (sessionId != null) {
                    exchange.getResponseHeaders().set("Mcp-Session-Id", sessionId);
                }
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
            } else {
                sendJson(exchange, 200, outcome.response, outcome.sessionId != null ? outcome.sessionId : sessionId);
            }
        } else {
            sendJson(exchange, 400, jsonRpcError(null, -32600, "Invalid JSON-RPC request"), null);
        }
    }

    private boolean isAuthorized(HttpExchange exchange) {
        if (config.mcpAuthToken == null || config.mcpAuthToken.isBlank()) {
            return true;
        }
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth == null) {
            return false;
        }
        return auth.equals("Bearer " + config.mcpAuthToken);
    }

    private record RpcOutcome(JsonObject response, String sessionId) {}

    private RpcOutcome dispatchRequest(JsonObject req, String caller) {
        JsonElement id = req.get("id");
        boolean isNotification = (id == null || id.isJsonNull());
        String method = req.has("method") && req.get("method").isJsonPrimitive()
                ? req.get("method").getAsString()
                : "";
        JsonObject params = (req.has("params") && req.get("params").isJsonObject())
                ? req.getAsJsonObject("params")
                : new JsonObject();

        if (isNotification) {
            // notifications/initialized, notifications/cancelled, etc.
            return new RpcOutcome(null, null);
        }

        return switch (method) {
            case "initialize" -> {
                String clientVersion = params.has("protocolVersion") && params.get("protocolVersion").isJsonPrimitive()
                        ? params.get("protocolVersion").getAsString()
                        : DEFAULT_PROTOCOL_VERSION;
                JsonObject result = new JsonObject();
                result.addProperty("protocolVersion", clientVersion);

                JsonObject capabilities = new JsonObject();
                JsonObject toolsCap = new JsonObject();
                toolsCap.addProperty("listChanged", false);
                capabilities.add("tools", toolsCap);
                result.add("capabilities", capabilities);

                JsonObject serverInfo = new JsonObject();
                serverInfo.addProperty("name", "minecraft-fabric-mcp");
                serverInfo.addProperty("version", AgyTerminalMod.version());
                result.add("serverInfo", serverInfo);
                result.addProperty("instructions",
                        "Live Minecraft 26.2 Fabric server MCP. Start with get_situational_state, and use one high-level tool instead of many small steps: "
                                + "unionclef_command gathers, crafts, smelts, fights and travels by itself, walk_to and manage_container handle the details too. "
                                + "The player defends themselves and eats while you work. "
                                + "If a result has urgentAlerts or interrupted, the player is in danger: deal with that first. "
                                + "capture_pov shows what the player sees, or a build from outside. manage_waypoints and find_stored_items know places and chests from earlier sessions. Build with WorldEdit through run_command ('//pos1 x,y,z', '//pos2 x,y,z', '//set stone', '//undo')."
                                + (caller == null ? "" : " This terminal belongs to player " + caller
                                + "; tools act on that player when 'player' is omitted."));

                yield new RpcOutcome(jsonRpcResult(id, result), UUID.randomUUID().toString());
            }
            case "ping" -> new RpcOutcome(jsonRpcResult(id, new JsonObject()), null);
            case "tools/list" -> {
                JsonObject result = new JsonObject();
                result.add("tools", toolHandler.listTools());
                yield new RpcOutcome(jsonRpcResult(id, result), null);
            }
            case "tools/call" -> {
                String toolName = params.has("name") && params.get("name").isJsonPrimitive()
                        ? params.get("name").getAsString()
                        : "";
                JsonObject toolArgs = (params.has("arguments") && params.get("arguments").isJsonObject())
                        ? params.getAsJsonObject("arguments")
                        : new JsonObject();
                if (toolName.isBlank()) {
                    yield new RpcOutcome(jsonRpcError(id, -32602, "Missing tool name"), null);
                }
                ToolCallResult callRes = toolHandler.callTool(toolName, toolArgs, caller);
                JsonObject result = new JsonObject();
                JsonArray content = new JsonArray();
                JsonObject textItem = new JsonObject();
                textItem.addProperty("type", "text");
                textItem.addProperty("text", callRes.text());
                content.add(textItem);
                if (callRes.jpeg() != null) {
                    JsonObject imageItem = new JsonObject();
                    imageItem.addProperty("type", "image");
                    imageItem.addProperty("data", Base64.getEncoder().encodeToString(callRes.jpeg()));
                    imageItem.addProperty("mimeType", "image/jpeg");
                    content.add(imageItem);
                }
                result.add("content", content);
                result.addProperty("isError", callRes.isError());
                yield new RpcOutcome(jsonRpcResult(id, result), null);
            }
            case "resources/list" -> {
                JsonObject result = new JsonObject();
                result.add("resources", new JsonArray());
                yield new RpcOutcome(jsonRpcResult(id, result), null);
            }
            case "prompts/list" -> {
                JsonObject result = new JsonObject();
                result.add("prompts", new JsonArray());
                yield new RpcOutcome(jsonRpcResult(id, result), null);
            }
            default -> new RpcOutcome(jsonRpcError(id, -32601, "Method not found: " + method), null);
        };
    }

    private static JsonObject jsonRpcResult(JsonElement id, JsonObject result) {
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        if (id != null) resp.add("id", id);
        resp.add("result", result);
        return resp;
    }

    private static JsonObject jsonRpcError(JsonElement id, int code, String message) {
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        if (id != null) resp.add("id", id);
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message);
        resp.add("error", err);
        return resp;
    }

    private static void sendJson(HttpExchange exchange, int status, JsonElement body, String sessionId) throws IOException {
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        if (sessionId != null && !sessionId.isBlank()) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", sessionId);
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
