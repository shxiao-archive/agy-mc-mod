package com.agy.mc.client.control;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;

public final class Hotbar {
    private Hotbar() {}

    /** Takes the item from one of the 36 main inventory slots into the hand, as with the number keys. */
    public static boolean select(Minecraft client, LocalPlayer player, int slot) {
        Inventory inventory = player.getInventory();
        if (slot == inventory.getSelectedSlot()) return true;
        if (slot < 9) {
            inventory.setSelectedSlot(slot);
            return true;
        }
        if (player.containerMenu != player.inventoryMenu) return false; // the server only accepts clicks in the open menu
        int target = inventory.getSelectedSlot();
        for (int i = 0; i < 9; i++) {
            if (inventory.getItem(i).isEmpty()) {
                target = i;
                break;
            }
        }
        client.gameMode.handleContainerInput(player.inventoryMenu.containerId, slot, target, ContainerInput.SWAP, player);
        inventory.setSelectedSlot(target);
        return true;
    }
}
