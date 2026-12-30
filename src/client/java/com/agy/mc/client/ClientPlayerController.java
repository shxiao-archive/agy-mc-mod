package com.agy.mc.client;

import com.agy.mc.network.TerminalPayloads;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Client-side 3D A* waypoint follower, entity tracker, and Carpet-inspired ActionPack controller.
 */
public final class ClientPlayerController {
    private static final int MAX_CONTINUOUS_TICKS = 20 * 600;

    private static final class ActionState {
        final String trigger; // "once", "continuous", "interval"
        final int interval;
        int remainingTicks;
        int cooldown = 0;

        ActionState(String trigger, int interval, int durationTicks) {
            this.trigger = trigger;
            this.interval = Math.max(1, interval);
            this.remainingTicks = durationTicks > 0
                    ? Math.min(durationTicks, MAX_CONTINUOUS_TICKS)
                    : ("once".equals(trigger) ? 1 : MAX_CONTINUOUS_TICKS);
        }
    }

    // Navigation state
    private static String activeMode = "idle"; // "idle", "move", "walk_to", "path", "follow"
    private static double targetX, targetY, targetZ;
    private static final Deque<BlockPos> waypoints = new ArrayDeque<>();
    private static double tolerance = 1.0;
    private static int followEntityId = -1;
    private static boolean holdForward, holdBackward, holdLeft, holdRight, holdJump, holdSneak, holdSprint;
    private static int moveRemainingTicks = 0;

    // Anti-stuck detector for waypoint following
    private static double lastCheckX, lastCheckZ;
    private static int stuckTicks = 0;
    private static long lastDoorClickMs = 0;

    // Carpet-style concurrent action pack
    private static final Map<String, ActionState> activeActions = new HashMap<>();
    private static boolean keysApplied = false;
    private static boolean holdingUse = false;
    private static boolean holdingAttackDestroy = false;

    private ClientPlayerController() {}

    public static void handleControl(Minecraft client, TerminalPayloads.PlayerControlPayload payload) {
        LocalPlayer player = client.player;
        if (player == null) {
            stopAll(client);
            return;
        }

        switch (payload.mode()) {
            case "stop" -> stopAll(client);
            case "look" -> {
                player.setYRot(payload.yaw());
                player.setXRot(Mth.clamp(payload.pitch(), -90.0f, 90.0f));
                player.setYHeadRot(payload.yaw());
            }
            case "move" -> {
                stopMovementOnly(client);
                activeMode = "move";
                holdForward = payload.forward();
                holdBackward = payload.backward();
                holdLeft = payload.left();
                holdRight = payload.right();
                holdJump = payload.jump();
                holdSneak = payload.sneak();
                holdSprint = payload.sprint();
                moveRemainingTicks = Math.max(1, Math.min(payload.durationTicks(), 20 * 60));
            }
            case "walk_to" -> {
                stopMovementOnly(client);
                activeMode = "walk_to";
                targetX = payload.x();
                targetY = payload.y();
                targetZ = payload.z();
                holdSprint = payload.sprint();
                holdSneak = payload.sneak();
                tolerance = Math.max(0.4, payload.tolerance());
                moveRemainingTicks = Math.max(10, Math.min(payload.durationTicks(), 20 * 120));
                resetStuck(player);
            }
            default -> stopAll(client);
        }
    }

    public static void handlePath(Minecraft client, TerminalPayloads.PlayerPathPayload payload) {
        LocalPlayer player = client.player;
        if (player == null || payload.waypoints().isEmpty()) {
            stopMovementOnly(client);
            return;
        }
        stopMovementOnly(client);
        waypoints.clear();
        waypoints.addAll(payload.waypoints());
        activeMode = "path";
        holdSprint = payload.sprint();
        holdSneak = payload.sneak();
        tolerance = Math.max(0.5, payload.tolerance());
        moveRemainingTicks = Math.max(20, Math.min(payload.durationTicks(), 20 * 120));
        resetStuck(player);
    }

    public static void handleAction(Minecraft client, TerminalPayloads.PlayerActionPayload payload) {
        LocalPlayer player = client.player;
        if (player == null) {
            stopAll(client);
            return;
        }

        String action = payload.action().toLowerCase();
        String trigger = payload.trigger().toLowerCase();

        if ("all".equals(action)) {
            stopAll(client);
            return;
        }

        if ("follow".equals(action)) {
            if ("stop".equals(trigger)) {
                stopMovementOnly(client);
                return;
            }
            stopMovementOnly(client);
            activeMode = "follow";
            followEntityId = payload.targetEntityId();
            tolerance = Math.max(1.2, payload.followDistance());
            holdSprint = payload.sprint();
            holdSneak = false;
            moveRemainingTicks = payload.durationTicks() > 0
                    ? Math.min(payload.durationTicks(), MAX_CONTINUOUS_TICKS)
                    : 20 * 60;
            resetStuck(player);
            return;
        }

        if ("stop".equals(trigger)) {
            activeActions.remove(action);
            releaseActionSideEffects(client, action);
            return;
        }

        activeActions.put(action, new ActionState(trigger, payload.intervalTicks(), payload.durationTicks()));
    }

    public static void tick(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null || client.level == null) {
            if (keysApplied || !activeActions.isEmpty()) {
                stopAll(client);
            }
            return;
        }

        boolean moveActive = !"idle".equals(activeMode);
        if (!moveActive && activeActions.isEmpty()) {
            if (keysApplied || holdingUse || holdingAttackDestroy) {
                releaseAllKeys(client);
            }
            return;
        }

        boolean wantF = false, wantB = false, wantL = false, wantR = false;
        boolean wantJump = false, wantSneak = false, wantSprint = false;

        // 1. Movement / Navigation tick
        if (moveActive) {
            if (moveRemainingTicks <= 0) {
                activeMode = "idle";
                followEntityId = -1;
                waypoints.clear();
            } else {
                moveRemainingTicks--;
                if ("move".equals(activeMode)) {
                    wantF = holdForward;
                    wantB = holdBackward;
                    wantL = holdLeft;
                    wantR = holdRight;
                    wantJump = holdJump;
                    wantSneak = holdSneak;
                    wantSprint = holdSprint;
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

                        steerTowards(player, dx, dy, dz, false, 40.0f);
                        wantF = true;
                        wantSneak = holdSneak;
                        // Only sprint on flat/longer stretches so we don't overshoot jumps or corners
                        wantSprint = holdSprint && !holdSneak && dy <= 0.2 && horizDist > 1.6;
                        boolean needStepJump = (dy > 0.35 && horizDist < 2.2)
                                || player.horizontalCollision
                                || player.isInWater();

                        if (horizDist < 2.5 && isClosedDoor(client.level.getBlockState(wp))) {
                            wantSneak = false; // sneaking would use the held item instead of the door
                            openDoor(client, player, wp);
                        }

                        updateStuck(player);
                        if (stuckTicks > 14) {
                            needStepJump = true;
                            // Brief side nudge to clear corner/fence snag
                            wantL = ((stuckTicks / 6) % 2 == 0);
                            wantR = !wantL;
                        }
                        wantJump = needStepJump;
                    }
                } else if ("walk_to".equals(activeMode)) {
                    double dx = targetX - player.getX();
                    double dy = targetY - player.getY();
                    double dz = targetZ - player.getZ();
                    double horizDist = Math.sqrt(dx * dx + dz * dz);
                    if (horizDist <= tolerance && Math.abs(dy) <= Math.max(2.5, tolerance + 1.5)) {
                        activeMode = "idle";
                    } else {
                        steerTowards(player, dx, dy, dz, false, 35.0f);
                        wantF = true;
                        wantJump = player.horizontalCollision || player.isInWater() || (dy > 0.45 && horizDist < 2.2);
                        wantSneak = holdSneak;
                        wantSprint = holdSprint && !holdSneak;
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
                        steerTowards(player, dx, (target.getEyeY() - player.getEyeY()), dz, true, 30.0f);
                        if (horizDist > tolerance) {
                            wantF = true;
                            wantJump = player.horizontalCollision || player.isInWater() || (dy > 0.6 && horizDist < 2.5);
                            wantSprint = holdSprint && horizDist > tolerance + 2.0;
                            updateStuck(player);
                            if (stuckTicks > 14) {
                                wantJump = true;
                                wantL = ((stuckTicks / 6) % 2 == 0);
                                wantR = !wantL;
                            }
                        } else {
                            resetStuck(player);
                        }
                    }
                }
            }
        }

        // 2. Carpet-style ActionPack tick
        boolean shouldHoldUseThisTick = false;
        boolean shouldHoldMineThisTick = false;

        Iterator<Map.Entry<String, ActionState>> it = activeActions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ActionState> entry = it.next();
            String name = entry.getKey();
            ActionState st = entry.getValue();

            boolean fireNow = false;
            if ("continuous".equals(st.trigger) || "once".equals(st.trigger)) {
                fireNow = true;
            } else if ("interval".equals(st.trigger)) {
                if (st.cooldown <= 0) {
                    fireNow = true;
                    st.cooldown = st.interval;
                }
                st.cooldown--;
            }

            if (fireNow) {
                switch (name) {
                    case "jump" -> wantJump = true;
                    case "sneak" -> wantSneak = true;
                    case "sprint" -> wantSprint = true;
                    case "attack" -> {
                        if ("continuous".equals(st.trigger)) {
                            shouldHoldMineThisTick = performContinuousAttackOrMine(client, player);
                        } else {
                            performSingleAttack(client, player);
                        }
                    }
                    case "use" -> {
                        if ("continuous".equals(st.trigger)) {
                            shouldHoldUseThisTick = true;
                            performContinuousUse(client, player);
                        } else {
                            performSingleUse(client, player);
                        }
                    }
                    default -> {
                    }
                }
            }

            st.remainingTicks--;
            if (st.remainingTicks <= 0 || "once".equals(st.trigger)) {
                it.remove();
                releaseActionSideEffects(client, name);
            }
        }

        if (holdingUse && !shouldHoldUseThisTick) {
            if (client.gameMode != null && player.isUsingItem()) {
                client.gameMode.releaseUsingItem(player);
            }
            if (client.options != null) client.options.keyUse.setDown(false);
            holdingUse = false;
        }
        if (holdingAttackDestroy && !shouldHoldMineThisTick) {
            if (client.gameMode != null) client.gameMode.stopDestroyBlock();
            if (client.options != null) client.options.keyAttack.setDown(false);
            holdingAttackDestroy = false;
        }

        if (!"idle".equals(activeMode) || wantJump || wantSneak || wantSprint) {
            applyMovementKeys(client.options, wantF, wantB, wantL, wantR, wantJump, wantSneak, wantSprint);
            if (wantSprint && wantF && !wantSneak) {
                player.setSprinting(true);
            }
        } else if (keysApplied) {
            releaseMovementKeys(client);
        }
    }

    private static boolean isClosedDoor(BlockState state) {
        return state.getBlock() instanceof DoorBlock door && door.type().canOpenByHand() && !state.getValue(DoorBlock.OPEN)
                || state.getBlock() instanceof FenceGateBlock && !state.getValue(FenceGateBlock.OPEN);
    }

    private static void openDoor(Minecraft client, LocalPlayer player, BlockPos pos) {
        // A second click before the server answers would close it again.
        if (client.gameMode == null || player.isSecondaryUseActive() || System.currentTimeMillis() - lastDoorClickMs < 500) return;
        lastDoorClickMs = System.currentTimeMillis();
        client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                new BlockHitResult(Vec3.atCenterOf(pos), player.getDirection().getOpposite(), pos, false));
        player.swing(InteractionHand.MAIN_HAND);
    }

    private static void resetStuck(LocalPlayer player) {
        lastCheckX = player.getX();
        lastCheckZ = player.getZ();
        stuckTicks = 0;
    }

    private static void updateStuck(LocalPlayer player) {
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

    private static void steerTowards(LocalPlayer player, double dx, double dy, double dz,
                                     boolean adjustPitch, float maxYawStep) {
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

    private static void performSingleAttack(Minecraft client, LocalPlayer player) {
        if (client.gameMode == null) return;
        HitResult hit = client.hitResult;
        if (hit instanceof EntityHitResult ehr) {
            client.gameMode.attack(player, ehr.getEntity());
            player.swing(InteractionHand.MAIN_HAND);
        } else if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
            client.gameMode.startDestroyBlock(bhr.getBlockPos(), bhr.getDirection());
            player.swing(InteractionHand.MAIN_HAND);
        } else {
            player.swing(InteractionHand.MAIN_HAND);
        }
    }

    private static boolean performContinuousAttackOrMine(Minecraft client, LocalPlayer player) {
        if (client.gameMode == null) return false;
        HitResult hit = client.hitResult;
        if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
            if (!holdingAttackDestroy) {
                client.gameMode.startDestroyBlock(bhr.getBlockPos(), bhr.getDirection());
            } else {
                client.gameMode.continueDestroyBlock(bhr.getBlockPos(), bhr.getDirection());
            }
            player.swing(InteractionHand.MAIN_HAND);
            holdingAttackDestroy = true;
            return true;
        }
        if (hit instanceof EntityHitResult ehr) {
            if (player.getAttackStrengthScale(0.0f) >= 0.98f) {
                client.gameMode.attack(player, ehr.getEntity());
                player.swing(InteractionHand.MAIN_HAND);
            }
            return false;
        }
        return false;
    }

    private static void performSingleUse(Minecraft client, LocalPlayer player) {
        if (client.gameMode == null) return;
        HitResult hit = client.hitResult;
        if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
            var res = client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, bhr);
            if (res.consumesAction()) {
                player.swing(InteractionHand.MAIN_HAND);
                return;
            }
        }
        client.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        player.swing(InteractionHand.MAIN_HAND);
    }

    private static void performContinuousUse(Minecraft client, LocalPlayer player) {
        if (client.gameMode == null) return;
        if (client.options != null) {
            client.options.keyUse.setDown(true);
        }
        holdingUse = true;
        if (!player.isUsingItem()) {
            HitResult hit = client.hitResult;
            if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
                var res = client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, bhr);
                if (res.consumesAction()) {
                    player.swing(InteractionHand.MAIN_HAND);
                    return;
                }
            }
            client.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        }
    }

    private static void releaseActionSideEffects(Minecraft client, String action) {
        if (client == null) return;
        if ("use".equals(action)) {
            if (client.gameMode != null && client.player != null && client.player.isUsingItem()) {
                client.gameMode.releaseUsingItem(client.player);
            }
            if (client.options != null) client.options.keyUse.setDown(false);
            holdingUse = false;
        } else if ("attack".equals(action)) {
            if (client.gameMode != null) client.gameMode.stopDestroyBlock();
            if (client.options != null) client.options.keyAttack.setDown(false);
            holdingAttackDestroy = false;
        } else if ("jump".equals(action) && client.options != null) {
            client.options.keyJump.setDown(false);
        } else if ("sneak".equals(action) && client.options != null) {
            client.options.keyShift.setDown(false);
        } else if ("sprint".equals(action) && client.options != null) {
            client.options.keySprint.setDown(false);
        }
    }

    private static void stopMovementOnly(Minecraft client) {
        activeMode = "idle";
        followEntityId = -1;
        moveRemainingTicks = 0;
        waypoints.clear();
        stuckTicks = 0;
        releaseMovementKeys(client);
    }

    public static void stop(Minecraft client) {
        stopAll(client);
    }

    public static void stopAll(Minecraft client) {
        activeMode = "idle";
        followEntityId = -1;
        moveRemainingTicks = 0;
        waypoints.clear();
        stuckTicks = 0;
        activeActions.clear();
        releaseAllKeys(client);
    }

    private static void applyMovementKeys(Options opts, boolean f, boolean b, boolean l, boolean r,
                                          boolean jump, boolean sneak, boolean sprint) {
        if (opts == null) return;
        opts.keyUp.setDown(f);
        opts.keyDown.setDown(b);
        opts.keyLeft.setDown(l);
        opts.keyRight.setDown(r);
        opts.keyJump.setDown(jump);
        opts.keyShift.setDown(sneak);
        opts.keySprint.setDown(sprint);
        keysApplied = true;
    }

    private static void releaseMovementKeys(Minecraft client) {
        if (client == null || client.options == null) {
            keysApplied = false;
            return;
        }
        Options opts = client.options;
        opts.keyUp.setDown(false);
        opts.keyDown.setDown(false);
        opts.keyLeft.setDown(false);
        opts.keyRight.setDown(false);
        opts.keyJump.setDown(false);
        opts.keyShift.setDown(false);
        opts.keySprint.setDown(false);
        keysApplied = false;
    }

    private static void releaseAllKeys(Minecraft client) {
        releaseMovementKeys(client);
        if (client != null) {
            if (client.gameMode != null) {
                if (client.player != null && client.player.isUsingItem()) {
                    client.gameMode.releaseUsingItem(client.player);
                }
                client.gameMode.stopDestroyBlock();
            }
            if (client.options != null) {
                client.options.keyUse.setDown(false);
                client.options.keyAttack.setDown(false);
            }
        }
        holdingUse = false;
        holdingAttackDestroy = false;
    }
}
