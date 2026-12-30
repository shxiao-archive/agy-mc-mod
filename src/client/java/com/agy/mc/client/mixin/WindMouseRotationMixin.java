package com.agy.mc.client.mixin;

import com.agy.mc.client.ClientAgent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** UnionClef turns the player's head like a mouse would, which stands still while a screen is open. So turn it directly then. */
@Pseudo
@Mixin(targets = "kaptainwutax.tungsten.util.WindMouseRotation", remap = false)
abstract class WindMouseRotationMixin {
    /** UnionClef itself forgets a target that nobody has renewed for this long. */
    private static final long STALE_MILLIS = 600;

    @Shadow private float targetYaw;
    @Shadow private float targetPitch;
    @Shadow private boolean hasTarget;
    @Shadow private long lastRefreshMs;

    @Inject(method = "applyRenderStep", at = @At("HEAD"))
    private void agyterminal$aimBehindScreens(LocalPlayer player, CallbackInfo ci) {
        if (hasTarget && player != null && System.currentTimeMillis() - lastRefreshMs < STALE_MILLIS
                && ClientAgent.worksBehind(Minecraft.getInstance().gui.screen())) {
            player.setYRot(player.getYRot() + Mth.wrapDegrees(targetYaw - player.getYRot()));
            player.setXRot(targetPitch);
        }
    }
}
