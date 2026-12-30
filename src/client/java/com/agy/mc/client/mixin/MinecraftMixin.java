package com.agy.mc.client.mixin;

import com.agy.mc.client.ClientAgent;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The AI digs, hits and places by pressing the game's keys, which do nothing while a screen is open or the mouse is free. So
 * the terminal, the chat and the pause menu do not count for the keys while the AI works. What is typed there never becomes
 * a key press in the game.
 */
@Mixin(Minecraft.class)
abstract class MinecraftMixin {
    @ModifyExpressionValue(method = {"tick", "handleKeybinds"},
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Gui;screen()Lnet/minecraft/client/gui/screens/Screen;"))
    private Screen agyterminal$workBehindScreens(Screen screen) {
        return ClientAgent.worksBehind(screen) ? null : screen;
    }

    @ModifyExpressionValue(method = "handleKeybinds",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/MouseHandler;isMouseGrabbed()Z"))
    private boolean agyterminal$digWithoutMouse(boolean grabbed) {
        return grabbed || ClientAgent.isSteering();
    }
}
