package com.agy.mc.client.control;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** Turning the head, and looking before leaping. */
public final class Steering {
    private Steering() {}

    public static void towards(LocalPlayer player, double dx, double dy, double dz, boolean adjustPitch, float maxYawStep) {
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        if (horizDist > 0.001) {
            float desiredYaw = (float) (Math.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
            float deltaYaw = Mth.wrapDegrees(desiredYaw - player.getYRot());
            float newYaw = player.getYRot() + Mth.clamp(deltaYaw, -maxYawStep, maxYawStep);
            player.setYRot(newYaw);
            player.setYHeadRot(newYaw);
        }
        if (adjustPitch && horizDist > 0.001) {
            float desiredPitch = (float) (-(Math.atan2(dy, horizDist) * (180.0 / Math.PI)));
            float deltaPitch = desiredPitch - player.getXRot();
            player.setXRot(Mth.clamp(player.getXRot() + Mth.clamp(deltaPitch, -18.0f, 18.0f), -90.0f, 90.0f));
        }
    }

    /** Looks straight at a point. */
    public static void lookAt(LocalPlayer player, Vec3 point) {
        Vec3 d = point.subtract(player.getEyePosition());
        float yaw = (float) (Mth.atan2(d.z, d.x) * (180.0 / Math.PI)) - 90.0f;
        player.setYRot(player.getYRot() + Mth.wrapDegrees(yaw - player.getYRot()));
        player.setYHeadRot(player.getYRot());
        player.setXRot(Mth.clamp((float) -(Mth.atan2(d.y, d.horizontalDistance()) * (180.0 / Math.PI)), -90.0f, 90.0f));
    }

    /** Whether a step in this direction, relative to where the player looks, ends on ground without a deep fall or lava. */
    public static boolean isSafeStep(LocalPlayer player, double forward, double left) {
        double yaw = Math.toRadians(player.getYRot());
        double dx = -Math.sin(yaw) * forward + Math.cos(yaw) * left;
        double dz = Math.cos(yaw) * forward + Math.sin(yaw) * left;
        Level level = player.level();
        BlockPos.MutableBlockPos pos = BlockPos.containing(player.getX() + dx, player.getY() + 0.1, player.getZ() + dz).mutable();
        for (int depth = 0; depth <= 3; depth++, pos.move(0, -1, 0)) {
            if (level.getFluidState(pos).is(FluidTags.LAVA)) return false;
            if (depth > 0 && !level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()) return true;
        }
        return false;
    }
}
