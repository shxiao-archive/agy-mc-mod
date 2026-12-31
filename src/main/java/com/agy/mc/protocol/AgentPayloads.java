package com.agy.mc.protocol;

import com.agy.mc.AgyTerminalMod;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Requests from the server to a player's client and their answers (new in 2.0). The older one-way packets stay in
 * {@link com.agy.mc.network.TerminalPayloads}, so 1.0.12 clients keep working.
 */
public final class AgentPayloads {
    private static final int MAX_JSON = 16384;
    /** A response with id 0 and this text answers nothing: the player pressed the key that stops the AI. */
    public static final String STOP_KEY = "{\"event\":\"player_stop\"}";

    private AgentPayloads() {}

    private static Identifier channel(String path) {
        return Identifier.fromNamespaceAndPath(AgyTerminalMod.MOD_ID, path);
    }

    /** Server to client: please do {@code op}. */
    public record AgentRequest(int id, String op, String json) implements CustomPacketPayload {
        public static final Type<AgentRequest> TYPE = new Type<>(channel("agent_request"));
        public static final StreamCodec<FriendlyByteBuf, AgentRequest> CODEC = StreamCodec.of(
                (buf, p) -> {
                    buf.writeVarInt(p.id());
                    buf.writeUtf(p.op(), 32);
                    buf.writeUtf(p.json(), MAX_JSON);
                },
                buf -> new AgentRequest(buf.readVarInt(), buf.readUtf(32), buf.readUtf(MAX_JSON)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** Client to server: the one final answer to a request, sent when it is done. */
    public record AgentResponse(int id, String json) implements CustomPacketPayload {
        public static final Type<AgentResponse> TYPE = new Type<>(channel("agent_response"));
        public static final StreamCodec<FriendlyByteBuf, AgentResponse> CODEC = StreamCodec.of(
                (buf, p) -> {
                    buf.writeVarInt(p.id());
                    buf.writeUtf(p.json(), MAX_JSON);
                },
                buf -> new AgentResponse(buf.readVarInt(), buf.readUtf(MAX_JSON)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** Client to server: part of an image. The response follows after the last part. */
    public record AgentImagePart(int id, byte[] data) implements CustomPacketPayload {
        /** Below the 32 KiB at which the server disconnects a client. */
        public static final int MAX_BYTES = 30000;
        /** Limits what a client can make the server hold in memory. */
        public static final int MAX_IMAGE_BYTES = 1024 * 1024;

        public static final Type<AgentImagePart> TYPE = new Type<>(channel("agent_image"));
        public static final StreamCodec<FriendlyByteBuf, AgentImagePart> CODEC = StreamCodec.of(
                (buf, p) -> {
                    buf.writeVarInt(p.id());
                    buf.writeByteArray(p.data());
                },
                buf -> new AgentImagePart(buf.readVarInt(), buf.readByteArray(MAX_BYTES)));

        public static List<AgentImagePart> split(int id, byte[] image) {
            List<AgentImagePart> parts = new ArrayList<>();
            for (int from = 0; from < image.length; from += MAX_BYTES) {
                parts.add(new AgentImagePart(id, Arrays.copyOfRange(image, from, Math.min(image.length, from + MAX_BYTES))));
            }
            return parts;
        }

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public static void registerTypes() {
        PayloadTypeRegistry.clientboundPlay().register(AgentRequest.TYPE, AgentRequest.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(AgentResponse.TYPE, AgentResponse.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(AgentImagePart.TYPE, AgentImagePart.CODEC);
    }
}
