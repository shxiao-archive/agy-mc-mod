package com.agy.mc.client.reflex;

import com.agy.mc.client.control.Hotbar;
import com.agy.mc.client.control.MoveKeys;
import com.agy.mc.client.control.Steering;
import com.agy.mc.game.ItemChoice;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Comparator;
import java.util.function.Predicate;

/** Keeps the player alive between the decisions of the model, 20 times a second. */
public final class ReflexEngine {
    private static final int HUNGRY = 14;
    private static final int MAX_EATING_TICKS = 60;

    private ReflexConfig config = ReflexConfig.DEFAULT;
    private String doing = "";
    private int eatingTicks;
    private int slotBeforeEating;

    public ReflexConfig config() {
        return config;
    }

    public void configure(ReflexConfig config) {
        this.config = config;
    }

    /** What a reflex is doing right now, or an empty string. */
    public String doing() {
        return doing;
    }

    public void reset(Minecraft client) {
        if (eatingTicks > 0) stopEating(client, client.player);
        config = ReflexConfig.DEFAULT;
        doing = "";
    }

    /**
     * @param fighting a combat task is running, which looks after threats itself
     * @param handsBusy an action is using the held item
     * @return true while a reflex needs the controls; then everything else has to wait
     */
    public boolean tick(Minecraft client, LocalPlayer player, MoveKeys keys, boolean aiInControl, boolean fighting, boolean handsBusy) {
        doing = "";
        boolean on = config.isOn(aiInControl) && player.isAlive() && !player.isSpectator() && !player.getAbilities().instabuild;
        if (!on) {
            if (eatingTicks > 0) stopEating(client, player);
            return false;
        }
        if (config.escapeHazards() && escape(player, keys)) {
            if (eatingTicks > 0) stopEating(client, player);
            return true;
        }
        if (config.autoEat() && !handsBusy && eat(client, player, fighting)) {
            doing = "eating";
            return true;
        }
        if (config.selfDefense() && !fighting && defend(client, player, keys)) {
            return true;
        }
        if (config.autoTool() && client.gameMode.isDestroying() && client.hitResult instanceof BlockHitResult hit
                && !player.level().getBlockState(hit.getBlockPos()).isAir()) {
            Hotbar.select(client, player, ItemChoice.toolFor(player.getInventory(), player.level().getBlockState(hit.getBlockPos())));
        }
        return false;
    }

    // ------------------------------------------------------------ hazards

    private boolean escape(LocalPlayer player, MoveKeys keys) {
        Level level = player.level();
        if (player.isInLava()) {
            doing = "getting out of lava";
            swimTo(player, keys, nearest(player, 6, pos -> isDryGround(level, pos)));
            return true;
        }
        if (player.isUnderWater() && player.getAirSupply() < player.getMaxAirSupply() * 0.4) {
            doing = "coming up for air";
            BlockPos above = BlockPos.containing(player.getEyePosition()).above();
            BlockPos air = level.getBlockState(above).getCollisionShape(level, above).isEmpty() ? null
                    : nearest(player, 10, pos -> pos.getY() >= player.getY() && level.getBlockState(pos).isAir());
            swimTo(player, keys, air);
            return true;
        }
        if (player.isOnFire() && !player.fireImmune()) {
            BlockPos water = nearest(player, 5, pos -> level.getFluidState(pos).is(FluidTags.WATER));
            if (water != null && !player.isInWater()) {
                doing = "putting out the fire";
                swimTo(player, keys, water);
                return true;
            }
        }
        return false;
    }

    /** Up, and towards the target if there is one. */
    private static void swimTo(LocalPlayer player, MoveKeys keys, BlockPos target) {
        boolean swimming = player.isInLava() || player.isInWater();
        keys.jump = swimming || player.horizontalCollision;
        if (target == null) return;
        Vec3 to = Vec3.atBottomCenterOf(target).subtract(player.position());
        Steering.towards(player, to.x, 0, to.z, false, 60);
        keys.forward = to.horizontalDistance() > 0.3;
        keys.sprint = !swimming;
    }

    private static boolean isDryGround(Level level, BlockPos pos) {
        return level.getBlockState(pos).getCollisionShape(level, pos).isEmpty() && level.getFluidState(pos).isEmpty()
                && level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty()
                && !level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty();
    }

    private static BlockPos nearest(LocalPlayer player, int radius, Predicate<BlockPos> test) {
        return BlockPos.findClosestMatch(player.blockPosition(), radius, radius, test).map(BlockPos::immutable).orElse(null);
    }

    // ------------------------------------------------------------ eating

    private boolean eat(Minecraft client, LocalPlayer player, boolean fighting) {
        if (eatingTicks > 0) {
            boolean done = eatingTicks > 2 && !player.isUsingItem();
            if (done || ++eatingTicks > MAX_EATING_TICKS) {
                stopEating(client, player);
                return false;
            }
            return true;
        }
        int food = player.getFoodData().getFoodLevel();
        boolean hurt = player.getHealth() < player.getMaxHealth() * 0.6 && food < 18; // below 18 nothing heals
        if (food > HUNGRY && !hurt || !player.canEat(false) || player.isUsingItem()) return false;
        if (player.isUnderWater() || fighting || nearestThreat(player, 6) != null) return false;
        int slot = ItemChoice.food(player.getInventory());
        if (slot < 0) return false;
        int before = player.getInventory().getSelectedSlot();
        if (!Hotbar.select(client, player, slot)) return false;
        slotBeforeEating = before;
        client.options.keyUse.setDown(true); // released, the game would stop eating
        client.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        eatingTicks = 1;
        return true;
    }

    private void stopEating(Minecraft client, LocalPlayer player) {
        eatingTicks = 0;
        client.options.keyUse.setDown(false);
        if (player == null) return;
        if (player.isUsingItem() && client.gameMode != null) client.gameMode.releaseUsingItem(player);
        player.getInventory().setSelectedSlot(slotBeforeEating);
    }

    // ------------------------------------------------------------ threats

    private boolean defend(Minecraft client, LocalPlayer player, MoveKeys keys) {
        Mob threat = nearestThreat(player, 6);
        if (threat == null) return false;
        if (threat instanceof Creeper creeper && isAboutToExplode(creeper)) {
            doing = "running from a creeper";
            flee(player, threat, keys);
            return true;
        }
        if (player.isWithinEntityInteractionRange(threat, 0) && player.hasLineOfSight(threat) && !player.isUsingItem()) {
            doing = "fighting back";
            int weapon = ItemChoice.weapon(player.getInventory());
            if (weapon < 9 && !client.gameMode.isDestroying()) Hotbar.select(client, player, weapon);
            if (player.getAttackStrengthScale(0.5f) >= 0.95f) {
                client.gameMode.attack(player, threat);
                player.swing(InteractionHand.MAIN_HAND);
            }
        }
        return false; // hitting needs no steering, so the walk goes on
    }

    static boolean isAboutToExplode(Creeper creeper) {
        return creeper.getSwellDir() > 0 || creeper.isIgnited();
    }

    static void flee(LocalPlayer player, Mob from, MoveKeys keys) {
        Vec3 away = player.position().subtract(from.position());
        Steering.towards(player, away.x, 0, away.z, false, 90);
        keys.forward = Steering.isSafeStep(player, 1.2, 0);
        keys.left = !keys.forward && Steering.isSafeStep(player, 0, 1.2);
        keys.right = !keys.forward && !keys.left && Steering.isSafeStep(player, 0, -1.2);
        keys.sprint = keys.forward;
        keys.jump = player.horizontalCollision;
    }

    /** Neutral mobs such as endermen count only once they are angry. */
    private static Mob nearestThreat(LocalPlayer player, double range) {
        return player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(range),
                        mob -> mob instanceof Enemy && mob.isAlive() && !mob.isInvisible() && (!(mob instanceof NeutralMob) || mob.isAggressive()))
                .stream().min(Comparator.comparingDouble(mob -> mob.distanceToSqr(player))).orElse(null);
    }
}
