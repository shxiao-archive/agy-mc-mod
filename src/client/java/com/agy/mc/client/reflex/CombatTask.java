package com.agy.mc.client.reflex;

import com.agy.mc.client.control.ClientTask;
import com.agy.mc.client.control.Hotbar;
import com.agy.mc.client.control.MoveKeys;
import com.agy.mc.client.control.Steering;
import com.agy.mc.game.ItemChoice;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.phys.Vec3;

/** Fights one target up close: distance, aim, strafing, critical hits, shield, creepers and retreat. */
public final class CombatTask implements ClientTask {
    private static final int STUCK_TICKS = 50;
    private static final int RETREAT_TICKS = 80;
    private static final double RETREAT_DISTANCE = 12;

    private final int entityId;
    private final double retreatHealth;
    private int ticks;
    private int hits;
    private boolean strafeLeft;
    private double closest = Double.MAX_VALUE;
    private int ticksSinceCloser;
    private int retreating;
    private boolean blocking;

    public CombatTask(int entityId, double retreatHealth) {
        this.entityId = entityId;
        this.retreatHealth = retreatHealth;
    }

    @Override
    public JsonObject tick(Minecraft client, LocalPlayer player, MoveKeys keys) {
        ticks++;
        if (!player.isAlive()) return end("player_died");
        if (!(client.level.getEntity(entityId) instanceof LivingEntity target) || !target.isAlive()) return end("target_gone");
        double distance = player.distanceTo(target);

        if (retreating > 0 || player.getHealth() <= retreatHealth) {
            lowerShield(client);
            if (++retreating > RETREAT_TICKS || distance > RETREAT_DISTANCE) return end("retreated_low_health");
            if (target instanceof Mob mob) {
                ReflexEngine.flee(player, mob, keys);
            }
            return null;
        }
        if (target instanceof Creeper creeper && ReflexEngine.isAboutToExplode(creeper) && distance < 6) {
            lowerShield(client);
            ReflexEngine.flee(player, creeper, keys);
            ticksSinceCloser = 0;
            return null;
        }

        Hotbar.select(client, player, ItemChoice.weapon(player.getInventory()));
        Steering.lookAt(player, aimPoint(target));
        boolean inReach = player.isWithinEntityInteractionRange(target, 0) && player.hasLineOfSight(target);
        float charge = player.getAttackStrengthScale(0.5f);

        move(player, target, keys, distance, inReach);
        // A hit while falling is critical, so jump early enough to come down when the weapon is ready.
        if (inReach && charge > 0.7f && charge < 0.95f && player.onGround() && !blocking) keys.jump = true;

        boolean rising = !player.onGround() && player.getDeltaMovement().y > -0.05 && !player.isInWater() && !player.onClimbable();
        if (inReach && charge >= 0.95f && !rising) {
            lowerShield(client);
            client.gameMode.attack(player, target);
            player.swing(InteractionHand.MAIN_HAND);
            hits++;
        } else if (hasShield(player) && charge < 0.5f && distance < 4.5 && player.getHealth() <= retreatHealth + 6) {
            raiseShield(client, player);
        } else if (blocking && charge >= 0.8f) {
            lowerShield(client);
        }

        if (inReach || distance < closest - 0.3) {
            closest = distance;
            ticksSinceCloser = 0;
        } else if (++ticksSinceCloser > STUCK_TICKS) {
            return end("stuck");
        }
        return null;
    }

    private void move(LocalPlayer player, Entity target, MoveKeys keys, double distance, boolean inReach) {
        if (!inReach) {
            boolean steep = target.getY() - player.getY() > 0.6 && distance < 3;
            keys.forward = steep || Steering.isSafeStep(player, 0.8, 0) || player.isInWater();
            keys.sprint = keys.forward && distance > 3.5;
            keys.jump = keys.forward && (player.horizontalCollision || player.isInWater() || steep);
            return;
        }
        // Mobs reach less far than the player: stay at the edge of the own reach and keep circling.
        keys.back = distance < 2.2 && Steering.isSafeStep(player, -0.8, 0);
        keys.forward = distance > 2.8 && Steering.isSafeStep(player, 0.8, 0);
        if (ticks % 25 == 0) strafeLeft = !strafeLeft;
        if (!Steering.isSafeStep(player, 0, strafeLeft ? 0.8 : -0.8)) strafeLeft = !strafeLeft;
        if (Steering.isSafeStep(player, 0, strafeLeft ? 0.8 : -0.8)) {
            keys.left = strafeLeft;
            keys.right = !strafeLeft;
        }
    }

    /** A little ahead of a moving target, at chest height. */
    private static Vec3 aimPoint(LivingEntity target) {
        Vec3 motion = target.position().subtract(target.xOld, target.yOld, target.zOld);
        return target.position().add(motion.x, target.getBbHeight() * 0.7, motion.z);
    }

    private static boolean hasShield(LocalPlayer player) {
        return player.getOffhandItem().has(DataComponents.BLOCKS_ATTACKS);
    }

    private void raiseShield(Minecraft client, LocalPlayer player) {
        client.options.keyUse.setDown(true);
        if (!player.isUsingItem()) client.gameMode.useItem(player, InteractionHand.OFF_HAND);
        blocking = true;
    }

    private void lowerShield(Minecraft client) {
        if (!blocking) return;
        blocking = false;
        client.options.keyUse.setDown(false);
        if (client.player != null && client.player.isUsingItem()) client.gameMode.releaseUsingItem(client.player);
    }

    @Override
    public void close(Minecraft client) {
        lowerShield(client);
    }

    private JsonObject end(String reason) {
        JsonObject out = ClientTask.end(reason);
        out.addProperty("hits", hits);
        return out;
    }
}
