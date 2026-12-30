package com.agy.mc.mcp;

import com.agy.mc.config.AgyConfig;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class MinecraftMcpServerTest {

    @Test
    void streamableHttpMcpLifecycleAndAuth() throws Exception {
        AgyConfig cfg = new AgyConfig();
        cfg.mcpHost = "127.0.0.1";
        cfg.mcpPort = 0; // ephemeral port
        cfg.mcpAuthToken = "test-secret-token";

        MinecraftMcpServer.ToolHandler fakeTools = new MinecraftMcpServer.ToolHandler() {
            @Override
            public JsonArray listTools() {
                JsonArray arr = new JsonArray();
                JsonObject t = new JsonObject();
                t.addProperty("name", "get_server_status");
                t.addProperty("description", "Mock status tool");
                t.add("inputSchema", new JsonObject());
                arr.add(t);
                return arr;
            }

            @Override
            public ToolCallResult callTool(String name, JsonObject arguments, String caller) {
                if ("get_server_status".equals(name)) {
                    return ToolCallResult.ok("{\"tps\":20.0,\"caller\":\"" + caller + "\"}");
                }
                if ("capture_pov".equals(name)) {
                    return ToolCallResult.image(new JsonObject(), new byte[]{(byte) 0xFF, (byte) 0xD8, 1});
                }
                return ToolCallResult.error("Unknown tool: " + name);
            }
        };

        MinecraftMcpServer server = new MinecraftMcpServer(cfg, fakeTools);
        server.start();
        try {
            HttpClient client = HttpClient.newHttpClient();
            URI mcpUri = URI.create(server.getEndpointUrl());

            // 1. Missing auth -> 401
            HttpResponse<String> unauth = client.send(
                    HttpRequest.newBuilder(mcpUri)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(401, unauth.statusCode());

            // 2. initialize -> 200 + Mcp-Session-Id
            String initReq = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"test\",\"version\":\"1.0\"}}}";
            HttpResponse<String> initResp = client.send(
                    HttpRequest.newBuilder(mcpUri)
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer test-secret-token")
                            .POST(HttpRequest.BodyPublishers.ofString(initReq))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, initResp.statusCode());
            String sessionId = initResp.headers().firstValue("Mcp-Session-Id").orElse("");
            assertFalse(sessionId.isBlank());
            JsonObject initJson = JsonParser.parseString(initResp.body()).getAsJsonObject();
            assertEquals("minecraft-fabric-mcp", initJson.getAsJsonObject("result").getAsJsonObject("serverInfo").get("name").getAsString());

            // 3. notifications/initialized -> 202 Accepted
            HttpResponse<String> notifResp = client.send(
                    HttpRequest.newBuilder(mcpUri)
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer test-secret-token")
                            .header("Mcp-Session-Id", sessionId)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(202, notifResp.statusCode());

            // 4. tools/list -> contains get_server_status
            HttpResponse<String> listResp = client.send(
                    HttpRequest.newBuilder(mcpUri)
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer test-secret-token")
                            .header("Mcp-Session-Id", sessionId)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, listResp.statusCode());
            JsonArray tools = JsonParser.parseString(listResp.body()).getAsJsonObject()
                    .getAsJsonObject("result").getAsJsonArray("tools");
            assertEquals(1, tools.size());
            assertEquals("get_server_status", tools.get(0).getAsJsonObject().get("name").getAsString());

            // 5. tools/call -> returns JSON text payload
            HttpResponse<String> callResp = client.send(
                    HttpRequest.newBuilder(mcpUri)
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer test-secret-token")
                            .header("Mcp-Session-Id", sessionId)
                            .header("X-Agy-Player", "Alice")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"get_server_status\",\"arguments\":{}}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, callResp.statusCode());
            JsonObject callResult = JsonParser.parseString(callResp.body()).getAsJsonObject().getAsJsonObject("result");
            assertFalse(callResult.get("isError").getAsBoolean());
            assertTrue(callResult.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString().contains("20.0"));
            assertTrue(callResp.body().contains("Alice"), "The tool must know whose terminal called it");

            // 6. an image comes as its own content block
            HttpResponse<String> imageResp = client.send(
                    HttpRequest.newBuilder(mcpUri)
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer test-secret-token")
                            .header("Mcp-Session-Id", sessionId)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"capture_pov\"}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            JsonArray content = JsonParser.parseString(imageResp.body()).getAsJsonObject().getAsJsonObject("result").getAsJsonArray("content");
            JsonObject image = content.get(1).getAsJsonObject();
            assertEquals("text", content.get(0).getAsJsonObject().get("type").getAsString());
            assertEquals("image", image.get("type").getAsString());
            assertEquals("image/jpeg", image.get("mimeType").getAsString());
            assertArrayEquals(new byte[]{(byte) 0xFF, (byte) 0xD8, 1}, Base64.getDecoder().decode(image.get("data").getAsString()));
        } finally {
            server.stop();
        }
    }
}
