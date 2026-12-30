package com.agy.mc.mixin;

import com.agy.mc.mcp.DirectMessages;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerPlayer.class)
abstract class ServerPlayerMixin {
    @Inject(method = "sendSystemMessage(Lnet/minecraft/network/chat/Component;Z)V", at = @At("HEAD"))
    private void agyterminal$overhear(Component message, boolean overlay, CallbackInfo ci) {
        if (!overlay) DirectMessages.onMessage(((ServerPlayer) (Object) this).getUUID(), message);
    }
}
