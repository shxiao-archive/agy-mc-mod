package com.agy.mc.client.mixin;

import com.agy.mc.client.ClientPlayerController;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MinecraftMixin {
    /** Without a screen open, the game would abort our digging every tick because the attack key is not held. */
    @Inject(method = "continueAttack", at = @At("HEAD"), cancellable = true)
    private void agyterminal$keepDigging(boolean down, CallbackInfo ci) {
        if (!down && ClientPlayerController.isDigging()) ci.cancel();
    }
}
