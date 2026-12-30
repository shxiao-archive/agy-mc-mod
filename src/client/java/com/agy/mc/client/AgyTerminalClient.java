package com.agy.mc.client;

import com.agy.mc.client.baritone.BaritoneLink;
import com.agy.mc.network.TerminalPayloads;
import com.agy.mc.protocol.AgentPayloads;
import com.agy.mc.terminal.TerminalBuffer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

public class AgyTerminalClient implements ClientModInitializer {
    private static final TerminalBuffer BUFFER = new TerminalBuffer(110, 30);
    private static volatile boolean sessionRunning = false;
    private static volatile String statusText = "Idle";

    @Override
    public void onInitializeClient() {
        ClientPlayNetworking.registerGlobalReceiver(TerminalPayloads.OpenTerminalPayload.TYPE, (payload, context) -> {
            sessionRunning = payload.sessionRunning();
            statusText = payload.statusInfo();
            if (!payload.sessionRunning()) {
                BUFFER.clear();
            }
            context.client().execute(() -> {
                if (!(context.client().gui.screen() instanceof AgyTerminalScreen)) {
                    context.client().gui.setScreen(new AgyTerminalScreen(BUFFER));
                }
            });
        });

        ClientPlayNetworking.registerGlobalReceiver(TerminalPayloads.TerminalOutputPayload.TYPE, (payload, context) ->
                BUFFER.feedBytes(payload.data())
        );

        ClientPlayNetworking.registerGlobalReceiver(TerminalPayloads.TerminalStatusPayload.TYPE, (payload, context) -> {
            sessionRunning = payload.running();
            statusText = payload.message();
        });

        ClientPlayNetworking.registerGlobalReceiver(TerminalPayloads.PlayerControlPayload.TYPE, (payload, context) ->
                context.client().execute(() -> ClientPlayerController.handleControl(context.client(), payload))
        );

        ClientPlayNetworking.registerGlobalReceiver(TerminalPayloads.PlayerActionPayload.TYPE, (payload, context) ->
                context.client().execute(() -> ClientPlayerController.handleAction(context.client(), payload))
        );

        ClientPlayNetworking.registerGlobalReceiver(TerminalPayloads.PlayerPathPayload.TYPE, (payload, context) ->
                context.client().execute(() -> ClientPlayerController.handlePath(context.client(), payload))
        );

        ClientPlayNetworking.registerGlobalReceiver(AgentPayloads.AgentRequest.TYPE, (payload, context) ->
                context.client().execute(() -> ClientAgent.handle(context.client(), payload))
        );

        ClientTickEvents.START_CLIENT_TICK.register(ClientPlayerController::tick);
        BaritoneLink.exitAfter(Thread.currentThread());

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            sessionRunning = false;
            statusText = "Disconnected";
            BUFFER.clear();
            ClientPlayerController.onDisconnect(client);
        });
    }

    public static TerminalBuffer getBuffer() {
        return BUFFER;
    }

    public static boolean isSessionRunning() {
        return sessionRunning;
    }

    static void setStatusText(String text) {
        statusText = text;
    }

    public static String getStatusText() {
        return statusText;
    }
}
