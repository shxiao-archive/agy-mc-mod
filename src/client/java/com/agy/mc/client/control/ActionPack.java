package com.agy.mc.client.control;

import com.agy.mc.network.TerminalPayloads;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/** Carpet-style actions: attack, use, jump, sneak and sprint once, continuously or at intervals, several at a time. */
public final class ActionPack {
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

    private final Map<String, ActionState> activeActions = new HashMap<>();
    private boolean holdingUse = false;
    private boolean holdingAttackDestroy = false;

    public boolean isActive() {
        return !activeActions.isEmpty();
    }

    public boolean isUsing() {
        return activeActions.containsKey("use");
    }

    public boolean isDigging() {
        return holdingAttackDestroy;
    }

    public void handle(Minecraft client, TerminalPayloads.PlayerActionPayload payload) {
        String action = payload.action().toLowerCase(Locale.ROOT);
        String trigger = payload.trigger().toLowerCase(Locale.ROOT);
        if ("stop".equals(trigger)) {
            activeActions.remove(action);
            releaseActionSideEffects(client, action);
            return;
        }
        activeActions.put(action, new ActionState(trigger, payload.intervalTicks(), payload.durationTicks()));
    }

    public void stop(Minecraft client) {
        activeActions.clear();
        if (holdingUse) releaseActionSideEffects(client, "use");
        if (holdingAttackDestroy) releaseActionSideEffects(client, "attack");
    }

    public void tick(Minecraft client, LocalPlayer player, MoveKeys keys) {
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
                    case "jump" -> keys.jump = true;
                    case "sneak" -> keys.sneak = true;
                    case "sprint" -> keys.sprint = true;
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
    }

    private void performSingleAttack(Minecraft client, LocalPlayer player) {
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

    private boolean performContinuousAttackOrMine(Minecraft client, LocalPlayer player) {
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

    private void performSingleUse(Minecraft client, LocalPlayer player) {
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

    private void performContinuousUse(Minecraft client, LocalPlayer player) {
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

    private void releaseActionSideEffects(Minecraft client, String action) {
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
}
