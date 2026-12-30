package com.agy.mc.client.mixin;

import com.agy.mc.client.AgyTerminalScreen;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** UnionClef closes screens before it does something, except the chat. The agy terminal should stay open just the same. */
@Pseudo
@Mixin(targets = "adris.altoclef.util.helpers.StorageHelper", remap = false)
abstract class StorageHelperMixin {
    @Inject(method = "closeScreen", at = @At("HEAD"), cancellable = true)
    private static void agyterminal$keepTerminal(CallbackInfo ci) {
        if (Minecraft.getInstance().gui.screen() instanceof AgyTerminalScreen) ci.cancel();
    }
}
