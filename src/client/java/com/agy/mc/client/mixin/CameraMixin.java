package com.agy.mc.client.mixin;

import com.agy.mc.client.vision.PovCapture;
import net.minecraft.client.Camera;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Draws a few frames from outside for capture_pov. Only the picture moves: the player stays where they are, on the server too. */
@Mixin(Camera.class)
abstract class CameraMixin {
    @Shadow
    protected abstract void setRotation(float yRot, float xRot);

    @Shadow
    protected abstract void setPosition(Vec3 position);

    @Inject(method = "alignWithEntity", at = @At("TAIL"))
    private void agyterminal$lookFromOutside(float partialTicks, CallbackInfo ci) {
        PovCapture.View view = PovCapture.view();
        if (view == null) return;
        setRotation(view.yaw(), view.pitch());
        setPosition(view.from());
    }
}
