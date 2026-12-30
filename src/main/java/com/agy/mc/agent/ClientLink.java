package com.agy.mc.agent;

import com.agy.mc.protocol.AgentPayloads.AgentImagePart;
import com.agy.mc.protocol.AgentPayloads.AgentRequest;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerPlayer;

import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Sends requests to player clients and matches the answers to them. */
public final class ClientLink {
    /** Work without a time limit: the answer comes when it is done. */
    private static final Set<String> TASKS = Set.of("walk", "break", "attack", "command", "hold");

    /** @param image JPEG bytes, or null */
    public record Reply(JsonObject json, byte[] image) {
        public String error() {
            return json.has("error") ? json.get("error").getAsString() : null;
        }
    }

    private record Pending(UUID player, String op, CompletableFuture<Reply> future, ByteArrayOutputStream image) {}

    private final Map<Integer, Pending> pending = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger();

    public static boolean supports(ServerPlayer player) {
        return ServerPlayNetworking.canSend(player, AgentRequest.TYPE);
    }

    /** Call on the server thread. */
    public CompletableFuture<Reply> send(ServerPlayer player, String op, JsonObject args) {
        CompletableFuture<Reply> future = new CompletableFuture<>();
        int id = register(player.getUUID(), op, future);
        if (!TASKS.contains(op)) {
            future.orTimeout(60, TimeUnit.SECONDS).whenComplete((reply, error) -> pending.remove(id));
        }
        ServerPlayNetworking.send(player, new AgentRequest(id, op, args.toString()));
        return future;
    }

    /** Sends something that needs no answer. Clients that do not know the op answer with an error, which nobody waits for. */
    public static void tell(ServerPlayer player, String op, JsonObject args) {
        if (supports(player)) ServerPlayNetworking.send(player, new AgentRequest(0, op, args.toString()));
    }

    int register(UUID player, String op, CompletableFuture<Reply> future) {
        int id = nextId.incrementAndGet();
        pending.put(id, new Pending(player, op, future, new ByteArrayOutputStream()));
        return id;
    }

    /** Ignores answers nobody asked this player for. */
    public void onResponse(UUID player, int id, String json) {
        Pending request = pending.get(id);
        if (request == null || !request.player().equals(player)) return;
        pending.remove(id);
        JsonObject answer;
        try {
            answer = JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException e) {
            request.future().completeExceptionally(new IllegalStateException("The game client sent an unreadable answer."));
            return;
        }
        request.future().complete(new Reply(answer, request.image().size() > 0 ? request.image().toByteArray() : null));
    }

    public void onImagePart(UUID player, int id, byte[] data) {
        Pending request = pending.get(id);
        if (request == null || !request.player().equals(player) || !request.op().equals("capture")) return;
        if (request.image().size() + data.length > AgentImagePart.MAX_IMAGE_BYTES) {
            pending.remove(id);
            request.future().completeExceptionally(new IllegalStateException("The image from the game client is too large."));
            return;
        }
        request.image().writeBytes(data);
    }

    public void onDisconnect(UUID player) {
        pending.values().removeIf(request -> {
            if (!request.player().equals(player)) return false;
            request.future().completeExceptionally(new IllegalStateException("The player left the game."));
            return true;
        });
    }
}
