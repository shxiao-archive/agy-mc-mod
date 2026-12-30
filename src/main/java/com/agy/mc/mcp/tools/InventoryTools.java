package com.agy.mc.mcp.tools;

import com.agy.mc.game.ItemChoice;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

public final class InventoryTools extends ToolSet {
    /** Never sent to a client: the game numbers the menus that players open from 1 to 100. */
    static final int MENU_ID = 101;

    private final NavigationTools navigation;

    public InventoryTools(ToolEnv env, NavigationTools navigation) {
        super(env);
        this.navigation = navigation;
    }

    @Override
    public List<McpTool> tools() {
        List<McpTool> tools = new ArrayList<>();
        tools.add(new McpTool(
                "manage_container",
                "Look into, store in or take from a chest, barrel, shulker box, ender chest, hopper, furnace or similar. Walks to it first if needed.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "action", prop("string", "inspect (default), deposit or withdraw"),
                        "x", prop("integer", "Container X (default: the nearest storage container within 24 blocks)"),
                        "y", prop("integer", "Container Y"),
                        "z", prop("integer", "Container Z"),
                        "items", prop("string", "Item IDs separated by commas. Omit for all: deposit then stores the main inventory but keeps the hotbar, armor and offhand."),
                        "count", prop("integer", "How many of each item to move (default: all)")
                ), List.of()),
                this::toolManageContainer
        ));
        tools.add(new McpTool(
                "select_hotbar_slot",
                "Switch the player's held item by hotbar slot index (0-8) or by item ID (searches hotbar/inventory and equips it).",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "slot", prop("integer", "Hotbar slot 0..8"),
                        "item", prop("string", "Item ID to find and equip (e.g. minecraft:diamond_pickaxe)")
                ), List.of()),
                args -> runOnServer(() -> toolSelectHotbarSlot(args))
        ));
        tools.add(new McpTool(
                "move_inventory_item",
                "Move or swap items between inventory slots (0-8 hotbar, 9-35 main inventory, or named slots: offhand, head, chest, legs, feet).",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "fromSlot", prop("string", "Source slot: '0'..'35', 'offhand', 'head', 'chest', 'legs', or 'feet'"),
                        "toSlot", prop("string", "Destination slot: '0'..'35', 'offhand', 'head', 'chest', 'legs', or 'feet'")
                ), List.of("fromSlot", "toSlot")),
                args -> runOnServer(() -> toolMoveInventoryItem(args))
        ));
        tools.add(new McpTool(
                "swap_hands",
                "Swap the player's main-hand and off-hand items (same as pressing F).",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC)
                ), List.of()),
                args -> runOnServer(() -> toolSwapHands(args))
        ));
        tools.add(new McpTool(
                "drop_item",
                "Make the player drop their currently held item (single item or entire stack).",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "dropAll", prop("boolean", "If true, drop the full stack; otherwise drop 1 item (default false)")
                ), List.of()),
                args -> runOnServer(() -> toolDropItem(args))
        ));
        return tools;
    }

    private ToolCallResult toolManageContainer(JsonObject args) {
        String action = optString(args, "action") == null ? "inspect" : optString(args, "action").trim().toLowerCase(Locale.ROOT);
        if (!Set.of("inspect", "deposit", "withdraw").contains(action)) {
            return ToolCallResult.error("Unsupported action: " + action + " (use inspect, deposit or withdraw)");
        }
        String player = navigation.playerName(args);
        BlockPos pos = args.has("x") && args.has("y") && args.has("z")
                ? new BlockPos(reqInt(args, "x"), reqInt(args, "y"), reqInt(args, "z"))
                : runOnServer(() -> {
                    ServerPlayer p = requirePlayer(player);
                    return findNearestBlock(p, 24, at -> {
                        BlockState state = p.level().getBlockState(at);
                        return state.getBlock() instanceof ChestBlock || state.getBlock() instanceof BarrelBlock || state.getBlock() instanceof ShulkerBoxBlock;
                    });
                });
        if (pos == null) return ToolCallResult.error("No storage container found within 24 blocks.");
        navigation.approachBlock(player, pos, 48, 20);
        return runOnServer(() -> useContainer(requirePlayer(player), pos, action, optStrings(args, "items"),
                Math.max(0, optInt(args, "count", Integer.MAX_VALUE))));
    }

    /** Works on the game's own menu for the block, so locks, loot tables and slot rules count as if the player had opened it. */
    private static ToolCallResult useContainer(ServerPlayer player, BlockPos pos, String action, List<String> items, int count) {
        Inventory inv = player.getInventory();
        AbstractContainerMenu menu = openMenu(player, pos);
        Map<String, Integer> moved = new TreeMap<>();
        JsonObject out = new JsonObject();
        try {
            List<Slot> container = menu.slots.stream().filter(slot -> slot.container != inv).toList();
            List<Slot> own = menu.slots.stream().filter(slot -> slot.container == inv
                    && (!items.isEmpty() || slot.getContainerSlot() >= 9) && slot.getContainerSlot() < ItemChoice.SLOTS).toList();
            Set<String> wanted = items.stream().map(ToolSet::withNamespace).collect(Collectors.toSet());
            if (!action.equals("inspect")) {
                for (Slot from : action.equals("deposit") ? own : container) {
                    String id = itemId(from.getItem());
                    int left = count - moved.getOrDefault(id, 0);
                    if (!from.hasItem() || left <= 0 || !wanted.isEmpty() && !wanted.contains(id)) continue;
                    int n = action.equals("deposit") ? store(from, container, left, player) : take(from, left, player);
                    if (n > 0) moved.merge(id, n, Integer::sum);
                }
                out.add(action.equals("deposit") ? "deposited" : "withdrawn", toJson(moved));
                if (moved.isEmpty()) out.addProperty("note", "Nothing was moved: no matching item, or no room for it.");
            }
            Map<String, Integer> contents = new TreeMap<>();
            container.stream().filter(Slot::hasItem).forEach(slot -> contents.merge(itemId(slot.getItem()), slot.getItem().getCount(), Integer::sum));
            out.add("contents", toJson(contents));
            out.addProperty("freeSlots", container.stream().filter(slot -> !slot.hasItem()).count());
        } finally {
            menu.removed(player);
        }
        player.inventoryMenu.broadcastChanges();
        out.addProperty("container", BuiltInRegistries.BLOCK.getKey(player.level().getBlockState(pos).getBlock()).toString());
        addPos(out, pos);
        out.addProperty("freeInventorySlots", inv.getNonEquipmentItems().stream().filter(ItemStack::isEmpty).count());
        return ToolCallResult.json(out);
    }

    /** The menu of a block in reach. Close it with removed(). */
    static AbstractContainerMenu openMenu(ServerPlayer player, BlockPos pos) {
        BlockState state = player.level().getBlockState(pos);
        String name = BuiltInRegistries.BLOCK.getKey(state.getBlock()) + " at " + pos.toShortString();
        if (!player.isWithinBlockInteractionRange(pos, 1.5)) {
            throw new IllegalArgumentException("Could not get within reach of " + name + ".");
        }
        if (state.is(Blocks.ENDER_CHEST)) {
            return ChestMenu.threeRows(MENU_ID, player.getInventory(), player.getEnderChestInventory());
        }
        MenuProvider provider = state.getMenuProvider(player.level(), pos);
        if (provider == null || !(player.level().getBlockEntity(pos) instanceof Container)) {
            throw new IllegalArgumentException("No container that can be opened: " + name + " (a chest needs free space above it).");
        }
        AbstractContainerMenu menu = provider.createMenu(MENU_ID, player.getInventory(), player);
        if (menu == null) {
            throw new IllegalArgumentException("Locked: " + name + ".");
        }
        return menu;
    }

    /** Moves up to count items of a kind from the player's inventory into a slot. */
    static int move(ServerPlayer player, String item, int count, Slot to) {
        Inventory inv = player.getInventory();
        int moved = 0;
        for (int i = 0; i < ItemChoice.SLOTS && moved < count; i++) {
            ItemStack stack = inv.getItem(i);
            if (itemId(stack).equals(item)) {
                int before = stack.getCount();
                to.safeInsert(stack, count - moved);
                moved += before - stack.getCount();
            }
        }
        return moved;
    }

    private static int store(Slot from, List<Slot> container, int count, ServerPlayer player) {
        int moved = 0;
        for (boolean onlyFillUp : new boolean[]{true, false}) {
            for (Slot to : container) {
                if (from.hasItem() && moved < count && (!onlyFillUp || to.hasItem())) {
                    ItemStack stack = from.safeTake(from.getItem().getCount(), Integer.MAX_VALUE, player);
                    int before = stack.getCount();
                    to.safeInsert(stack, count - moved);
                    moved += before - stack.getCount();
                    if (!stack.isEmpty()) from.set(stack);
                }
            }
        }
        return moved;
    }

    private static int take(Slot from, int count, ServerPlayer player) {
        Inventory inv = player.getInventory();
        if (!from.mayPickup(player)) return 0;
        // In creative mode the game would accept items without room for them and lose them.
        if (inv.getFreeSlot() < 0 && inv.getSlotWithRemainingSpace(from.getItem()) < 0) return 0;
        // Add a copy first: only what fits leaves the container.
        ItemStack copy = from.getItem().copyWithCount(Math.min(count, from.getItem().getCount()));
        int before = copy.getCount();
        inv.add(copy);
        int moved = before - copy.getCount();
        if (moved > 0) from.safeTake(moved, Integer.MAX_VALUE, player);
        return moved;
    }

    private ToolCallResult toolSelectHotbarSlot(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
        Inventory inv = player.getInventory();

        int slot = -1;
        String wanted = optString(args, "item");
        if (wanted != null && !wanted.isBlank()) {
            for (int i = 0; i < ItemChoice.SLOTS && slot < 0; i++) { // the hotbar comes first
                if (itemId(inv.getItem(i)).equals(withNamespace(wanted))) slot = i;
            }
            if (slot < 0) {
                return ToolCallResult.error("Item not found in player inventory: " + withNamespace(wanted));
            }
        } else if (args.has("slot")) {
            slot = reqInt(args, "slot");
            if (slot < 0 || slot > 8) {
                return ToolCallResult.error("Slot must be between 0 and 8.");
            }
        } else {
            return ToolCallResult.error("Provide either 'slot' (0..8) or 'item' ID.");
        }
        equip(player, slot);

        ItemStack held = inv.getSelectedItem();
        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("slot", inv.getSelectedSlot());
        out.addProperty("heldItem", describe(held));
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolMoveInventoryItem(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));

        String fromSpec = reqString(args, "fromSlot").trim().toLowerCase();
        String toSpec = reqString(args, "toSlot").trim().toLowerCase();

        ItemStack fromStack = getPlayerSlotItem(player, fromSpec).copy();
        ItemStack toStack = getPlayerSlotItem(player, toSpec).copy();
        setPlayerSlotItem(player, toSpec, fromStack);
        setPlayerSlotItem(player, fromSpec, toStack);
        player.inventoryMenu.broadcastChanges();

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("fromSlot", fromSpec);
        out.addProperty("toSlot", toSpec);
        out.addProperty("movedToDest", describe(fromStack));
        out.addProperty("swappedToSource", describe(toStack));
        return ToolCallResult.json(out);
    }

    private static ItemStack getPlayerSlotItem(ServerPlayer player, String spec) {
        return switch (spec) {
            case "offhand" -> player.getItemBySlot(EquipmentSlot.OFFHAND);
            case "head", "helmet" -> player.getItemBySlot(EquipmentSlot.HEAD);
            case "chest", "chestplate" -> player.getItemBySlot(EquipmentSlot.CHEST);
            case "legs", "leggings" -> player.getItemBySlot(EquipmentSlot.LEGS);
            case "feet", "boots" -> player.getItemBySlot(EquipmentSlot.FEET);
            default -> {
                int idx = parseInvIndex(spec);
                yield player.getInventory().getItem(idx);
            }
        };
    }

    private static void setPlayerSlotItem(ServerPlayer player, String spec, ItemStack stack) {
        switch (spec) {
            case "offhand" -> player.setItemSlot(EquipmentSlot.OFFHAND, stack);
            case "head", "helmet" -> player.setItemSlot(EquipmentSlot.HEAD, stack);
            case "chest", "chestplate" -> player.setItemSlot(EquipmentSlot.CHEST, stack);
            case "legs", "leggings" -> player.setItemSlot(EquipmentSlot.LEGS, stack);
            case "feet", "boots" -> player.setItemSlot(EquipmentSlot.FEET, stack);
            default -> player.getInventory().setItem(parseInvIndex(spec), stack);
        }
    }

    private static int parseInvIndex(String spec) {
        try {
            int idx = Integer.parseInt(spec);
            if (idx < 0 || idx > 35) {
                throw new IllegalArgumentException("Inventory slot index must be 0..35, got: " + idx);
            }
            return idx;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid slot spec '" + spec + "' (use 0..35, offhand, head, chest, legs, feet)");
        }
    }

    private ToolCallResult toolSwapHands(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));

        ItemStack main = player.getMainHandItem().copy();
        ItemStack off = player.getOffhandItem().copy();
        player.setItemInHand(InteractionHand.MAIN_HAND, off);
        player.setItemInHand(InteractionHand.OFF_HAND, main);
        player.inventoryMenu.broadcastChanges();

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("mainHand", describe(off));
        out.addProperty("offHand", describe(main));
        return ToolCallResult.json(out);
    }

    private ToolCallResult toolDropItem(JsonObject args) {
        ServerPlayer player = requirePlayer(optString(args, "player"));
        boolean dropAll = optBool(args, "dropAll", false);
        ItemStack before = player.getMainHandItem().copy();
        if (before.isEmpty()) {
            return ToolCallResult.error("Player is not holding any item.");
        }
        player.drop(dropAll);
        player.swing(InteractionHand.MAIN_HAND);

        JsonObject out = new JsonObject();
        out.addProperty("player", player.getName().getString());
        out.addProperty("droppedItem", itemId(before));
        out.addProperty("dropAll", dropAll);
        return ToolCallResult.json(out);
    }
}
