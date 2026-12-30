package com.agy.mc.network;

import com.agy.mc.AgyTerminalMod;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class TerminalPayloads {
    private TerminalPayloads() {}

    // ======================== Server -> Client ========================

    public record OpenTerminalPayload(boolean sessionRunning, String statusInfo) implements CustomPacketPayload {
        public static final Type<OpenTerminalPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(AgyTerminalMod.MOD_ID, "open_terminal"));
        public static final StreamCodec<FriendlyByteBuf, OpenTerminalPayload> CODEC = StreamCodec.of(
                (buf, p) -> {
                    buf.writeBoolean(p.sessionRunning());
                    buf.writeUtf(p.statusInfo(), 512);
                },
                buf -> new OpenTerminalPayload(buf.readBoolean(), buf.readUtf(512))
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record TerminalOutputPayload(byte[] data) implements CustomPacketPayload {
        public static final Type<TerminalOutputPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(AgyTerminalMod.MOD_ID, "terminal_output"));
        public static final StreamCodec<FriendlyByteBuf, TerminalOutputPayload> CODEC = StreamCodec.of(
                (buf, p) -> buf.writeByteArray(p.data()),
                buf -> new TerminalOutputPayload(buf.readByteArray(32768))
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record TerminalStatusPayload(boolean running, String message) implements CustomPacketPayload {
        public static final Type<TerminalStatusPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(AgyTerminalMod.MOD_ID, "terminal_status"));
        public static final StreamCodec<FriendlyByteBuf, TerminalStatusPayload> CODEC = StreamCodec.of(
                (buf, p) -> {
                    buf.writeBoolean(p.running());
                    buf.writeUtf(p.message(), 512);
                },
                buf -> new TerminalStatusPayload(buf.readBoolean(), buf.readUtf(512))
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record PlayerControlPayload(
            String mode,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            boolean forward,
            boolean backward,
            boolean left,
            boolean right,
            boolean jump,
            boolean sneak,
            boolean sprint,
            int durationTicks,
            double tolerance
    ) implements CustomPacketPayload {
        public static final Type<PlayerControlPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(AgyTerminalMod.MOD_ID, "player_control"));
        public static final StreamCodec<FriendlyByteBuf, PlayerControlPayload> CODEC = StreamCodec.of(
                (buf, p) -> {
                    buf.writeUtf(p.mode(), 32);
                    buf.writeDouble(p.x());
                    buf.writeDouble(p.y());
                    buf.writeDouble(p.z());
                    buf.writeFloat(p.yaw());
                    buf.writeFloat(p.pitch());
                    buf.writeBoolean(p.forward());
                    buf.writeBoolean(p.backward());
                    buf.writeBoolean(p.left());
                    buf.writeBoolean(p.right());
                    buf.writeBoolean(p.jump());
                    buf.writeBoolean(p.sneak());
                    buf.writeBoolean(p.sprint());
                    buf.writeVarInt(p.durationTicks());
                    buf.writeDouble(p.tolerance());
                },
                buf -> new PlayerControlPayload(
                        buf.readUtf(32),
                        buf.readDouble(),
                        buf.readDouble(),
                        buf.readDouble(),
                        buf.readFloat(),
                        buf.readFloat(),
                        buf.readBoolean(),
                        buf.readBoolean(),
                        buf.readBoolean(),
                        buf.readBoolean(),
                        buf.readBoolean(),
                        buf.readBoolean(),
                        buf.readBoolean(),
                        buf.readVarInt(),
                        buf.readDouble()
                )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record PlayerActionPayload(
            String action,
            String trigger,
            int intervalTicks,
            int durationTicks,
            int targetEntityId,
            double followDistance,
            boolean sprint
    ) implements CustomPacketPayload {
        public static final Type<PlayerActionPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(AgyTerminalMod.MOD_ID, "player_action"));
        public static final StreamCodec<FriendlyByteBuf, PlayerActionPayload> CODEC = StreamCodec.of(
                (buf, p) -> {
                    buf.writeUtf(p.action(), 32);
                    buf.writeUtf(p.trigger(), 32);
                    buf.writeVarInt(p.intervalTicks());
                    buf.writeVarInt(p.durationTicks());
                    buf.writeVarInt(p.targetEntityId());
                    buf.writeDouble(p.followDistance());
                    buf.writeBoolean(p.sprint());
                },
                buf -> new PlayerActionPayload(
                        buf.readUtf(32),
                        buf.readUtf(32),
                        buf.readVarInt(),
                        buf.readVarInt(),
                        buf.readVarInt(),
                        buf.readDouble(),
                        buf.readBoolean()
                )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record PlayerPathPayload(
            List<BlockPos> waypoints,
            boolean sprint,
            boolean sneak,
            int durationTicks,
            double tolerance
    ) implements CustomPacketPayload {
        public static final Type<PlayerPathPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(AgyTerminalMod.MOD_ID, "player_path"));
        public static final StreamCodec<FriendlyByteBuf, PlayerPathPayload> CODEC = StreamCodec.of(
                (buf, p) -> {
                    int count = Math.min(256, p.waypoints().size());
                    buf.writeVarInt(count);
                    for (int i = 0; i < count; i++) {
                        buf.writeBlockPos(p.waypoints().get(i));
                    }
                    buf.writeBoolean(p.sprint());
                    buf.writeBoolean(p.sneak());
                    buf.writeVarInt(p.durationTicks());
                    buf.writeDouble(p.tolerance());
                },
                buf -> {
                    int count = Math.max(0, Math.min(256, buf.readVarInt()));
                    List<BlockPos> pts = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        pts.add(buf.readBlockPos());
                    }
                    return new PlayerPathPayload(
                            pts,
                            buf.readBoolean(),
                            buf.readBoolean(),
                            buf.readVarInt(),
                            buf.readDouble()
                    );
                }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    // ======================== Client -> Server ========================

    public record TerminalOpenRequestPayload(int cols, int rows, boolean restart) implements CustomPacketPayload {
        public static final Type<TerminalOpenRequestPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(AgyTerminalMod.MOD_ID, "terminal_open_req"));
        public static final StreamCodec<FriendlyByteBuf, TerminalOpenRequestPayload> CODEC = StreamCodec.of(
                (buf, p) -> {
                    buf.writeVarInt(p.cols());
                    buf.writeVarInt(p.rows());
                    buf.writeBoolean(p.restart());
                },
                buf -> new TerminalOpenRequestPayload(buf.readVarInt(), buf.readVarInt(), buf.readBoolean())
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record TerminalInputPayload(byte[] data) implements CustomPacketPayload {
        /** The server disconnects a client that sends more than this in one packet. */
        public static final int MAX_BYTES = 16384;

        public static List<TerminalInputPayload> split(byte[] input) {
            List<TerminalInputPayload> packets = new ArrayList<>();
            for (int from = 0; from < input.length; from += MAX_BYTES) {
                packets.add(new TerminalInputPayload(Arrays.copyOfRange(input, from, Math.min(input.length, from + MAX_BYTES))));
            }
            return packets;
        }

        public static final Type<TerminalInputPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(AgyTerminalMod.MOD_ID, "terminal_input"));
        public static final StreamCodec<FriendlyByteBuf, TerminalInputPayload> CODEC = StreamCodec.of(
                (buf, p) -> buf.writeByteArray(p.data()),
                buf -> new TerminalInputPayload(buf.readByteArray(MAX_BYTES))
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record TerminalResizePayload(int cols, int rows) implements CustomPacketPayload {
        public static final Type<TerminalResizePayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(AgyTerminalMod.MOD_ID, "terminal_resize"));
        public static final StreamCodec<FriendlyByteBuf, TerminalResizePayload> CODEC = StreamCodec.of(
                (buf, p) -> {
                    buf.writeVarInt(p.cols());
                    buf.writeVarInt(p.rows());
                },
                buf -> new TerminalResizePayload(buf.readVarInt(), buf.readVarInt())
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record TerminalControlPayload(String action) implements CustomPacketPayload {
        public static final Type<TerminalControlPayload> TYPE =
                new Type<>(Identifier.fromNamespaceAndPath(AgyTerminalMod.MOD_ID, "terminal_control"));
        public static final StreamCodec<FriendlyByteBuf, TerminalControlPayload> CODEC = StreamCodec.of(
                (buf, p) -> buf.writeUtf(p.action(), 64),
                buf -> new TerminalControlPayload(buf.readUtf(64))
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public static void registerTypes() {
        PayloadTypeRegistry.clientboundPlay().register(OpenTerminalPayload.TYPE, OpenTerminalPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(TerminalOutputPayload.TYPE, TerminalOutputPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(TerminalStatusPayload.TYPE, TerminalStatusPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(PlayerControlPayload.TYPE, PlayerControlPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(PlayerActionPayload.TYPE, PlayerActionPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(PlayerPathPayload.TYPE, PlayerPathPayload.CODEC);

        PayloadTypeRegistry.serverboundPlay().register(TerminalOpenRequestPayload.TYPE, TerminalOpenRequestPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(TerminalInputPayload.TYPE, TerminalInputPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(TerminalResizePayload.TYPE, TerminalResizePayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(TerminalControlPayload.TYPE, TerminalControlPayload.CODEC);
    }
}
