package com.agy.mc.test;

import com.agy.mc.AgyTerminalMod;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;

/** Calls the tools over HTTP, like agy does, while the game goes on. */
final class Mcp {
    record Result(boolean isError, String text, String imageBase64) {
        JsonObject json() {
            return JsonParser.parseString(text).getAsJsonObject();
        }
    }

    private final HttpClient http = HttpClient.newHttpClient();
    private final ClientGameTestContext context;
    private final String player;
    private final String session;

    Mcp(ClientGameTestContext context, String player) {
        this.context = context;
        this.player = player;
        HttpResponse<String> hello = await(send("initialize", JsonParser.parseString(
                "{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"gametest\",\"version\":\"1\"}}").getAsJsonObject(), null));
        session = hello.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    JsonArray listTools() {
        return body(await(send("tools/list", new JsonObject(), session))).getAsJsonArray("tools");
    }

    Result call(String tool, String args) {
        return await(start(tool, args));
    }

    /** For things to do while the tool is still working. */
    CompletableFuture<Result> start(String tool, String args) {
        JsonObject params = new JsonObject();
        params.addProperty("name", tool);
        params.add("arguments", JsonParser.parseString(args));
        return send("tools/call", params, session).thenApply(response -> {
            JsonObject result = body(response);
            JsonArray content = result.getAsJsonArray("content");
            String image = content.size() > 1 ? content.get(1).getAsJsonObject().get("data").getAsString() : null;
            Result r = new Result(result.get("isError").getAsBoolean(), content.get(0).getAsJsonObject().get("text").getAsString(), image);
            AgyClientGameTest.LOGGER.info("{} {} -> {}{}", tool, args, r.isError() ? "ERROR " : "", r.text());
            return r;
        });
    }

    /** Runs every few ticks while a tool works. */
    Runnable watcher = () -> { };

    <T> T await(CompletableFuture<T> future) {
        for (int ticks = 0; !future.isDone(); ticks++) {
            if (ticks > 20 * 90) throw new AssertionError("The tool does not answer");
            context.waitTick();
            if (ticks % 4 == 0) watcher.run();
        }
        return future.join();
    }

    private CompletableFuture<HttpResponse<String>> send(String method, JsonObject params, String sessionId) {
        JsonObject rpc = new JsonObject();
        rpc.addProperty("jsonrpc", "2.0");
        rpc.addProperty("id", 1);
        rpc.addProperty("method", method);
        rpc.add("params", params);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(AgyTerminalMod.getMcpServer().getEndpointUrl()))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + AgyTerminalMod.getConfig().mcpAuthToken)
                .header("X-Agy-Player", player)
                .POST(HttpRequest.BodyPublishers.ofString(rpc.toString()));
        if (sessionId != null) request.header("Mcp-Session-Id", sessionId);
        return http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject body(HttpResponse<String> response) {
        JsonObject rpc = JsonParser.parseString(response.body()).getAsJsonObject();
        if (!rpc.has("result")) throw new AssertionError("MCP error: " + rpc);
        return rpc.getAsJsonObject("result");
    }
}
