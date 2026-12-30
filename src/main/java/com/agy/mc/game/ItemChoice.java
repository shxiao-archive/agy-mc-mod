package com.agy.mc.game;

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Set;
import java.util.function.ToDoubleFunction;

/** Picks the best item for a job from the hotbar and main inventory. Shared by the server tools and the client reflexes. */
public final class ItemChoice {
    public static final int SLOTS = 36;

    private ItemChoice() {}

    /** The slot of the best tool for a block. The held item wins ties. */
    public static int toolFor(Inventory inventory, BlockState block) {
        return best(inventory, stack -> toolScore(stack, block));
    }

    /** The slot of the weapon with the most damage over time. The held item wins ties. */
    public static int weapon(Inventory inventory) {
        return best(inventory, ItemChoice::weaponScore);
    }

    /** The slot of the most filling food that does no harm and is no treasure, or -1. */
    public static int food(Inventory inventory) {
        int slot = best(inventory, ItemChoice::foodScore);
        return foodScore(inventory.getItem(slot)) > 0 ? slot : -1;
    }

    public static boolean canHarvest(Inventory inventory, BlockState block) {
        if (!block.requiresCorrectToolForDrops()) return true;
        for (int slot = 0; slot < SLOTS; slot++) {
            if (inventory.getItem(slot).isCorrectToolForDrops(block)) return true;
        }
        return false;
    }

    private static int best(Inventory inventory, ToDoubleFunction<ItemStack> score) {
        int best = inventory.getSelectedSlot();
        double bestScore = score.applyAsDouble(inventory.getItem(best));
        for (int slot = 0; slot < SLOTS; slot++) {
            double s = score.applyAsDouble(inventory.getItem(slot));
            if (s > bestScore) {
                best = slot;
                bestScore = s;
            }
        }
        return best;
    }

    private static double toolScore(ItemStack stack, BlockState block) {
        if (isAlmostBroken(stack)) return 0;
        double speed = stack.getDestroySpeed(block);
        return block.requiresCorrectToolForDrops() && !stack.isCorrectToolForDrops(block) ? speed / 1000 : speed;
    }

    static double weaponScore(ItemStack stack) {
        if (isAlmostBroken(stack)) return 0;
        ItemAttributeModifiers modifiers = stack.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY);
        return modifiers.compute(Attributes.ATTACK_DAMAGE, 1.0, EquipmentSlot.MAINHAND)
                * modifiers.compute(Attributes.ATTACK_SPEED, 4.0, EquipmentSlot.MAINHAND);
    }

    private static double foodScore(ItemStack stack) {
        FoodProperties food = stack.get(DataComponents.FOOD);
        return food == null || Foods.AVOID.contains(stack.getItem()) ? 0 : food.nutrition() + food.saturation();
    }

    private static boolean isAlmostBroken(ItemStack stack) {
        return stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() <= 2;
    }

    /** Apart, so that loading this class does not need the item registry. */
    private static final class Foods {
        static final Set<Item> AVOID = Set.of(Items.ROTTEN_FLESH, Items.SPIDER_EYE, Items.POISONOUS_POTATO, Items.PUFFERFISH, Items.CHICKEN,
                Items.SUSPICIOUS_STEW, Items.CHORUS_FRUIT, Items.GOLDEN_APPLE, Items.ENCHANTED_GOLDEN_APPLE);
    }
}
