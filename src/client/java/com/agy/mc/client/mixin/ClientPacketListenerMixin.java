package com.agy.mc.client.mixin;

import net.minecraft.client.multiplayer.ClientPacketListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** UnionClef keeps chat lines that start with @ for itself, and "@agy ..." is how players talk to the agent. The priority puts us first. */
@Mixin(value = ClientPacketListener.class, priority = 900)
abstract class ClientPacketListenerMixin {
    @ModifyVariable(method = "sendChat", at = @At("HEAD"), argsOnly = true)
    private String agyterminal$letAgyThrough(String message) {
        return message.regionMatches(true, 0, "@agy", 0, 4) ? " " + message : message;
    }
}
