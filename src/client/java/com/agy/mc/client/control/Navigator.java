package com.agy.mc.client.control;

import com.agy.mc.network.TerminalPayloads;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.Deque;

/** Built-in movement: held keys, straight walks, waypoint paths from the server's A* search, and following an entity. */
public final class Navigator {
    static final int MAX_FOLLOW_TICKS = 20 * 600;

    private String activeMode = "idle"; // "idle", "move", "walk_to", "path", "follow"
    private double targetX, targetY, targetZ;
    private final Deque<BlockPos> waypoints = new ArrayDeque<>();
    private double tolerance = 1.0;
    private int followEntityId = -1;
    private boolean holdForward, holdBackward, holdLeft, holdRight, holdJump, holdSneak, holdSprint;
    private int moveRemainingTicks = 0;

    // Anti-stuck detector for waypoint following
    private double lastCheckX, lastCheckZ;
    private int stuckTicks = 0;
    private long lastDoorClickMs = 0;

    public boolean isActive() {
        return !"idle".equals(activeMode);
    }

    public void stop() {
        activeMode = "idle";
        followEntityId = -1;
        moveRemainingTicks = 0;
        waypoints.clear();
        stuckTicks = 0;
    }

    public void control(LocalPlayer player, TerminalPayloads.PlayerControlPayload payload) {
        stop();
        holdJump = payload.jump();
        holdSneak = payload.sneak();
        holdSprint = payload.sprint();
        activeMode = payload.mode();
        if ("move".equals(activeMode)) {
            holdForward = payload.forward();
            holdBackward = payload.backward();
            holdLeft = payload.left();
            holdRight = payload.right();
            moveRemainingTicks = Math.max(1, Math.min(payload.durationTicks(), 20 * 60));
        } else {
            targetX = payload.x();
            targetY = payload.y();
            targetZ = payload.z();
            tolerance = Math.max(0.4, payload.tolerance());
            moveRemainingTicks = Math.max(10, Math.min(payload.durationTicks(), 20 * 120));
            resetStuck(player);
        }
    }

    public void path(LocalPlayer player, TerminalPayloads.PlayerPathPayload payload) {
        stop();
        if (payload.waypoints().isEmpty()) return;
        waypoints.addAll(payload.waypoints());
        activeMode = "path";
        holdSprint = payload.sprint();
        holdSneak = payload.sneak();
        tolerance = Math.max(0.5, payload.tolerance());
        moveRemainingTicks = Math.max(20, Math.min(payload.durationTicks(), 20 * 120));
        resetStuck(player);
    }

    public void follow(LocalPlayer player, TerminalPayloads.PlayerActionPayload payload) {
        stop();
        activeMode = "follow";
        followEntityId = payload.targetEntityId();
        tolerance = Math.max(1.2, payload.followDistance());
        holdSprint = payload.sprint();
        holdSneak = false;
        moveRemainingTicks = payload.durationTicks() > 0 ? Math.min(payload.durationTicks(), MAX_FOLLOW_TICKS) : 20 * 60;
        resetStuck(player);
    }

    public void tick(Minecraft client, LocalPlayer player, MoveKeys keys) {
        if (!isActive()) return;
        if (moveRemainingTicks <= 0) {
            activeMode = "idle";
            followEntityId = -1;
            waypoints.clear();
        } else {
            moveRemainingTicks--;
            if ("move".equals(activeMode)) {
                keys.forward = holdForward;
                keys.back = holdBackward;
                keys.left = holdLeft;
                keys.right = holdRight;
                keys.jump = holdJump;
                keys.sneak = holdSneak;
                keys.sprint = holdSprint;
            } else if ("path".equals(activeMode)) {
                while (!waypoints.isEmpty()) {
                    BlockPos wp = waypoints.peekFirst();
                    double wx = wp.getX() + 0.5;
                    double wy = wp.getY();
                    double wz = wp.getZ() + 0.5;
                    double dx = wx - player.getX();
                    double dy = wy - player.getY();
                    double dz = wz - player.getZ();
                    double horizDist = Math.sqrt(dx * dx + dz * dz);
                    boolean isLast = (waypoints.size() == 1);
                    double reach = isLast ? Math.max(0.65, tolerance) : 0.78;
                    if (horizDist <= reach && Math.abs(dy) <= (isLast ? 2.0 : 1.35)) {
                        waypoints.pollFirst();
                        resetStuck(player);
                    } else {
                        break;
                    }
                }

                if (waypoints.isEmpty()) {
                    activeMode = "idle";
                } else {
                    BlockPos wp = waypoints.peekFirst();
                    double wx = wp.getX() + 0.5;
                    double wy = wp.getY();
                    double wz = wp.getZ() + 0.5;
                    double dx = wx - player.getX();
                    double dy = wy - player.getY();
                    double dz = wz - player.getZ();
                    double horizDist = Math.sqrt(dx * dx + dz * dz);

                    Steering.towards(player, dx, dy, dz, false, 40.0f);
                    keys.forward = true;
                    keys.sneak = holdSneak;
                    // Only sprint on flat/longer stretches so we don't overshoot jumps or corners
                    keys.sprint = holdSprint && !holdSneak && dy <= 0.2 && horizDist > 1.6;
                    boolean needStepJump = (dy > 0.35 && horizDist < 2.2)
                            || player.horizontalCollision
                            || player.isInWater();

                    if (horizDist < 2.5 && isClosedDoor(client.level.getBlockState(wp))) {
                        keys.sneak = false; // sneaking would use the held item instead of the door
                        openDoor(client, player, wp);
                    }

                    updateStuck(player);
                    if (stuckTicks > 14) {
                        needStepJump = true;
                        // Brief side nudge to clear corner/fence snag
                        keys.left = ((stuckTicks / 6) % 2 == 0);
                        keys.right = !keys.left;
                    }
                    keys.jump = needStepJump;
                    if (player.onClimbable() && Math.abs(dy) > 0.35 && horizDist < 0.5) {
                        // On a ladder: jump climbs, no key slides down, and any step sideways would leave it.
                        keys.forward = keys.left = keys.right = keys.sneak = keys.sprint = false;
                        keys.jump = dy > 0;
                    }
                }
            } else if ("walk_to".equals(activeMode)) {
                double dx = targetX - player.getX();
                double dy = targetY - player.getY();
                double dz = targetZ - player.getZ();
                double horizDist = Math.sqrt(dx * dx + dz * dz);
                if (horizDist <= tolerance && Math.abs(dy) <= Math.max(2.5, tolerance + 1.5)) {
                    activeMode = "idle";
                } else {
                    Steering.towards(player, dx, dy, dz, false, 35.0f);
                    keys.forward = true;
                    keys.jump = player.horizontalCollision || player.isInWater() || (dy > 0.45 && horizDist < 2.2);
                    keys.sneak = holdSneak;
                    keys.sprint = holdSprint && !holdSneak;
                }
            } else if ("follow".equals(activeMode)) {
                Entity target = client.level.getEntity(followEntityId);
                if (target == null || !target.isAlive()) {
                    activeMode = "idle";
                    followEntityId = -1;
                } else {
                    double dx = target.getX() - player.getX();
                    double dy = target.getY() - player.getY();
                    double dz = target.getZ() - player.getZ();
                    double horizDist = Math.sqrt(dx * dx + dz * dz);
                    Steering.towards(player, dx, (target.getEyeY() - player.getEyeY()), dz, true, 30.0f);
                    if (horizDist > tolerance) {
                        keys.forward = true;
                        keys.jump = player.horizontalCollision || player.isInWater() || (dy > 0.6 && horizDist < 2.5);
                        keys.sprint = holdSprint && horizDist > tolerance + 2.0;
                        updateStuck(player);
                        if (stuckTicks > 14) {
                            keys.jump = true;
                            keys.left = ((stuckTicks / 6) % 2 == 0);
                            keys.right = !keys.left;
                        }
                    } else {
                        resetStuck(player);
                    }
                }
            }
        }
    }

    private static boolean isClosedDoor(BlockState state) {
        return state.getBlock() instanceof DoorBlock door && door.type().canOpenByHand() && !state.getValue(DoorBlock.OPEN)
                || state.getBlock() instanceof FenceGateBlock && !state.getValue(FenceGateBlock.OPEN);
    }

    private void openDoor(Minecraft client, LocalPlayer player, BlockPos pos) {
        // A second click before the server answers would close it again.
        if (client.gameMode == null || player.isSecondaryUseActive() || System.currentTimeMillis() - lastDoorClickMs < 500) return;
        lastDoorClickMs = System.currentTimeMillis();
        client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                new BlockHitResult(Vec3.atCenterOf(pos), player.getDirection().getOpposite(), pos, false));
        player.swing(InteractionHand.MAIN_HAND);
    }

    private void resetStuck(LocalPlayer player) {
        lastCheckX = player.getX();
        lastCheckZ = player.getZ();
        stuckTicks = 0;
    }

    private void updateStuck(LocalPlayer player) {
        double movedSq = (player.getX() - lastCheckX) * (player.getX() - lastCheckX)
                + (player.getZ() - lastCheckZ) * (player.getZ() - lastCheckZ);
        if (movedSq < 0.0025) {
            stuckTicks++;
        } else {
            lastCheckX = player.getX();
            lastCheckZ = player.getZ();
            stuckTicks = 0;
        }
    }
}
