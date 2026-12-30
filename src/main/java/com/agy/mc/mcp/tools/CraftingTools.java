package com.agy.mc.mcp.tools;

import com.agy.mc.game.ItemChoice;
import com.agy.mc.mcp.McpTool;
import com.agy.mc.mcp.ToolCallResult;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.StackedItemContents;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.RecipeBookMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Crafting and smelting through the game's own menus, so recipes, remainders, statistics and experience count as usual. */
public final class CraftingTools extends ToolSet {
    private static final int STATION_RANGE = 24;

    private final NavigationTools navigation;

    public CraftingTools(ToolEnv env, NavigationTools navigation) {
        super(env);
        this.navigation = navigation;
    }

    @Override
    public List<McpTool> tools() {
        return List.of(new McpTool(
                "craft_item",
                "Craft an item from what the player carries. Small recipes need nothing else; for others it walks to a crafting table within " + STATION_RANGE + " blocks. If something is missing it says exactly what, and crafts nothing.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "item", prop("string", "Item ID to make (e.g. minecraft:stick, iron_pickaxe)"),
                        "count", prop("integer", "How many items (default 1, max 640); rounded up to whole recipes")
                ), List.of("item")),
                this::toolCraftItem
        ), new McpTool(
                "smelt_item",
                "Smelt or cook in the nearest furnace, blast furnace or smoker that fits: puts in the input and enough fuel, waits, and takes out the result. Without an item it only collects what is finished.",
                schema(Map.of(
                        "player", prop("string", PLAYER_DESC),
                        "item", prop("string", "What to smelt, or what to get (e.g. raw_iron or iron_ingot, beef, sand). Omit to collect finished items."),
                        "count", prop("integer", "How many to smelt (default 1, max 64)"),
                        "fuel", prop("string", "Fuel item ID (default: coal, charcoal, dried kelp blocks, coal blocks, then planks)"),
                        "x", prop("integer", "Furnace X (default: the nearest one that fits within " + STATION_RANGE + " blocks)"),
                        "y", prop("integer", "Furnace Y"),
                        "z", prop("integer", "Furnace Z"),
                        "maxSeconds", prop("number", "How long to wait for the result (default and max " + MAX_WAIT_SECONDS + "); one item takes 10 s, or 5 s in a blast furnace or smoker")
                ), List.of()),
                this::toolSmeltItem
        ));
    }

    // ---------------------------------------------------------------- crafting

    private record Choice(RecipeHolder<CraftingRecipe> recipe, int resultCount, int craftable) {}

    private ToolCallResult toolCraftItem(JsonObject args) {
        String player = navigation.playerName(args);
        String item = requireItem(reqString(args, "item"));
        int count = Math.max(1, Math.min(640, optInt(args, "count", 1)));

        Choice choice = runOnServer(() -> chooseRecipe(requirePlayer(player), item));
        int batches = Math.ceilDiv(count, choice.resultCount());
        if (choice.craftable() < batches) {
            return runOnServer(() -> {
                JsonObject out = new JsonObject();
                out.addProperty("error", "Missing ingredients for " + batches * choice.resultCount() + " " + item);
                out.add("missing", toJson(missing(choice.recipe().value().placementInfo().ingredients(), batches, requirePlayer(player).getInventory())));
                if (choice.craftable() > 0) out.addProperty("enoughFor", choice.craftable() * choice.resultCount());
                return ToolCallResult.errorJson(out);
            });
        }
        if (!fitsInventoryGrid(choice.recipe().value())) {
            BlockPos table = runOnServer(() -> {
                ServerPlayer p = requirePlayer(player);
                return findNearestBlock(p, STATION_RANGE, pos -> p.level().getBlockState(pos).is(Blocks.CRAFTING_TABLE));
            });
            if (table == null) {
                return ToolCallResult.error("This recipe needs a crafting table, and there is none within " + STATION_RANGE
                        + " blocks. Craft one (4 planks) and place it with use_item.");
            }
            navigation.approachBlock(player, table, 48, 20);
            if (!runOnServer(() -> requirePlayer(player).isWithinBlockInteractionRange(table, 1.5))) {
                return ToolCallResult.error("Could not reach the crafting table at " + table.toShortString() + ".");
            }
        }
        return runOnServer(() -> craft(requirePlayer(player), choice.recipe(), item, batches));
    }

    private ToolCallResult craft(ServerPlayer player, RecipeHolder<CraftingRecipe> recipe, String item, int batches) {
        Inventory inv = player.getInventory();
        CraftingMenu menu = new CraftingMenu(InventoryTools.MENU_ID, inv, ContainerLevelAccess.create(player.level(), player.blockPosition()));
        int made = 0;
        String problem = null;
        try {
            for (int i = 0; i < batches && problem == null; i++) {
                RecipeBookMenu.PostPlaceAction placed = menu.handlePlacement(false, false, recipe, player.level(), inv);
                ItemStack result = menu.getResultSlot().getItem().copy();
                if (placed == RecipeBookMenu.PostPlaceAction.PLACE_GHOST_RECIPE) {
                    problem = "Ran out of ingredients.";
                } else if (!itemId(result).equals(item)) {
                    problem = "The game did not allow this recipe. The player may have to unlock it first.";
                } else if (menu.quickMoveStack(player, CraftingMenu.RESULT_SLOT).isEmpty()) {
                    problem = "The inventory is full.";
                } else {
                    made += result.getCount();
                }
            }
        } finally {
            menu.removed(player); // gives back what is left in the grid
        }
        player.inventoryMenu.broadcastChanges();
        JsonObject out = new JsonObject();
        out.addProperty("item", item);
        out.addProperty("crafted", made);
        out.addProperty("nowInInventory", countItems(player).getOrDefault(item, 0));
        if (problem != null) out.addProperty("problem", problem);
        return made > 0 ? ToolCallResult.json(out) : ToolCallResult.errorJson(out);
    }

    /** Of all recipes for the item, the one the player can make most of; among equals one without a crafting table. */
    private Choice chooseRecipe(ServerPlayer player, String item) {
        ContextMap context = SlotDisplayContext.fromLevel(player.level());
        StackedItemContents carried = new StackedItemContents();
        player.getInventory().fillStackedContents(carried);
        return server.getRecipeManager().getRecipes().stream()
                .filter(holder -> holder.value() instanceof CraftingRecipe recipe && !recipe.placementInfo().isImpossibleToPlace())
                .flatMap(holder -> {
                    ItemStack result = result(holder.value(), context);
                    @SuppressWarnings("unchecked")
                    RecipeHolder<CraftingRecipe> recipe = (RecipeHolder<CraftingRecipe>) holder;
                    return itemId(result).equals(item)
                            ? Stream.of(new Choice(recipe, result.getCount(), carried.getBiggestCraftableStack(holder.value(), null))) : Stream.empty();
                })
                .max(Comparator.comparingInt(Choice::craftable).thenComparing(choice -> fitsInventoryGrid(choice.recipe().value()))
                        .thenComparing(choice -> -missing(choice.recipe().value().placementInfo().ingredients(), 1, player.getInventory()).size()))
                .orElseThrow(() -> new IllegalArgumentException("There is no crafting recipe for " + item + "."));
    }

    private static ItemStack result(Recipe<?> recipe, ContextMap context) {
        return recipe.display().isEmpty() ? ItemStack.EMPTY : recipe.display().getFirst().result().resolveForFirstStack(context);
    }

    private static boolean fitsInventoryGrid(CraftingRecipe recipe) {
        return recipe instanceof ShapedRecipe shaped ? shaped.getWidth() <= 2 && shaped.getHeight() <= 2
                : recipe.placementInfo().ingredients().size() <= 4;
    }

    /** What the inventory lacks, by ingredient. The pickiest ingredients choose first. */
    private static Map<String, Integer> missing(List<Ingredient> ingredients, int batches, Inventory inv) {
        int[] left = new int[ItemChoice.SLOTS];
        for (int slot = 0; slot < left.length; slot++) {
            left[slot] = inv.getItem(slot).getCount();
        }
        Map<String, Integer> missing = new TreeMap<>();
        ingredients.stream().sorted(Comparator.comparingLong(i -> i.items().count())).forEach(ingredient -> {
            int need = batches;
            for (int slot = 0; slot < left.length && need > 0; slot++) {
                if (left[slot] > 0 && ingredient.test(inv.getItem(slot))) {
                    int used = Math.min(need, left[slot]);
                    left[slot] -= used;
                    need -= used;
                }
            }
            if (need > 0) missing.merge(name(ingredient), need, Integer::sum);
        });
        return missing;
    }

    private static String name(Ingredient ingredient) {
        if (ingredient.display() instanceof SlotDisplay.TagSlotDisplay tag) return "#" + tag.tag().location();
        return ingredient.items().limit(4).map(item -> BuiltInRegistries.ITEM.getKey(item.value()).toString()).collect(Collectors.joining(" or "));
    }

    private static String requireItem(String name) {
        String id = withNamespace(name);
        Identifier parsed = Identifier.tryParse(id);
        if (parsed == null || !BuiltInRegistries.ITEM.containsKey(parsed)) {
            throw new IllegalArgumentException("Unknown item: " + name);
        }
        return id;
    }

    // ---------------------------------------------------------------- smelting

    private enum Station {
        BLAST_FURNACE(RecipeType.BLASTING), SMOKER(RecipeType.SMOKING), FURNACE(RecipeType.SMELTING);

        final RecipeType<? extends AbstractCookingRecipe> recipes;

        Station(RecipeType<? extends AbstractCookingRecipe> recipes) {
            this.recipes = recipes;
        }

        static Station of(BlockState state) {
            return state.is(Blocks.FURNACE) ? FURNACE : state.is(Blocks.BLAST_FURNACE) ? BLAST_FURNACE : state.is(Blocks.SMOKER) ? SMOKER : null;
        }
    }

    private ToolCallResult toolSmeltItem(JsonObject args) {
        String player = navigation.playerName(args);
        String wanted = optString(args, "item") == null || optString(args, "item").isBlank() ? null : requireItem(optString(args, "item"));
        int count = Math.max(1, Math.min(64, optInt(args, "count", 1)));
        BlockPos given = args.has("x") && args.has("y") && args.has("z") ? new BlockPos(reqInt(args, "x"), reqInt(args, "y"), reqInt(args, "z")) : null;

        String input = wanted == null ? null : runOnServer(() -> findInput(requirePlayer(player), wanted));
        BlockPos pos = runOnServer(() -> {
            ServerPlayer p = requirePlayer(player);
            if (given != null) return suits(p, given, input) ? given : null;
            return findNearestBlock(p, STATION_RANGE, at -> suits(p, at, input));
        });
        if (pos == null) {
            return ToolCallResult.error((given != null ? "That is no free furnace" : "No free furnace, blast furnace or smoker within " + STATION_RANGE + " blocks")
                    + (input == null ? " with finished items." : " that can take " + input + "."));
        }
        navigation.approachBlock(player, pos, 48, 20);

        JsonObject out = new JsonObject();
        out.addProperty("furnace", pos.toShortString());
        int[] collected = {0};
        int expected = input == null ? 0 : runOnServer(() -> load(requirePlayer(player), pos, input, count, optString(args, "fuel"), out));
        long deadline = System.currentTimeMillis() + (long) (waitSeconds(args, "maxSeconds", MAX_WAIT_SECONDS) * 1000);
        boolean done;
        do {
            done = runOnServer(() -> {
                ServerPlayer p = requirePlayer(player);
                AbstractContainerMenu menu = InventoryTools.openMenu(p, pos);
                try {
                    Slot result = menu.getSlot(AbstractFurnaceMenu.RESULT_SLOT);
                    boolean ready = !menu.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT).hasItem() || result.getItem().getCount() >= expected;
                    boolean lastChance = System.currentTimeMillis() >= deadline;
                    if ((ready || lastChance) && result.hasItem()) {
                        out.addProperty("result", itemId(result.getItem()));
                        int before = result.getItem().getCount();
                        menu.quickMoveStack(p, AbstractFurnaceMenu.RESULT_SLOT);
                        collected[0] = before - result.getItem().getCount();
                        p.inventoryMenu.broadcastChanges();
                    }
                    return ready || lastChance;
                } finally {
                    menu.removed(p);
                }
            });
        } while (!done && sleep(500));
        out.addProperty("collected", collected[0]);
        if (collected[0] < expected) {
            out.addProperty("stillSmelting", expected - collected[0]);
            out.addProperty("hint", "Call smelt_item without an item later to collect the rest.");
        }
        return ToolCallResult.json(out);
    }

    /** The carried item to put in: the wanted one itself, or one that smelts into it. */
    private String findInput(ServerPlayer player, String wanted) {
        String makesIt = null;
        for (ItemStack stack : player.getInventory().getNonEquipmentItems()) {
            for (Station station : Station.values()) {
                ItemStack result = stack.isEmpty() ? ItemStack.EMPTY : smelted(player, station, stack);
                if (result.isEmpty()) continue;
                if (itemId(stack).equals(wanted)) return wanted;
                if (itemId(result).equals(wanted)) makesIt = itemId(stack);
            }
        }
        if (makesIt == null) {
            throw new IllegalArgumentException("The player carries nothing to smelt for " + wanted + ".");
        }
        return makesIt;
    }

    private ItemStack smelted(ServerPlayer player, Station station, ItemStack stack) {
        SingleRecipeInput input = new SingleRecipeInput(stack);
        return server.getRecipeManager().getRecipeFor(station.recipes, input, player.level())
                .map(recipe -> recipe.value().assemble(input)).orElse(ItemStack.EMPTY);
    }

    /** With an input: a furnace that can smelt it and has room. Without: one with something to collect. */
    private boolean suits(ServerPlayer player, BlockPos pos, String input) {
        Station station = Station.of(player.level().getBlockState(pos));
        if (station == null || !(player.level().getBlockEntity(pos) instanceof net.minecraft.world.Container furnace)) return false;
        ItemStack result = furnace.getItem(AbstractFurnaceMenu.RESULT_SLOT);
        if (input == null) return !result.isEmpty();
        ItemStack loaded = furnace.getItem(AbstractFurnaceMenu.INGREDIENT_SLOT);
        ItemStack made = smelted(player, station, new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.parse(input))));
        return !made.isEmpty() && (loaded.isEmpty() || itemId(loaded).equals(input) && loaded.getCount() < loaded.getMaxStackSize())
                && (result.isEmpty() || result.is(made.getItem()) && result.getCount() < result.getMaxStackSize());
    }

    /** Fills input and fuel. Returns how many results will be waiting in the end. */
    private int load(ServerPlayer player, BlockPos pos, String input, int count, String fuelName, JsonObject out) {
        Station station = Station.of(player.level().getBlockState(pos));
        AbstractContainerMenu menu = InventoryTools.openMenu(player, pos);
        try {
            Slot inputSlot = menu.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT);
            Slot fuelSlot = menu.getSlot(AbstractFurnaceMenu.FUEL_SLOT);
            ItemStack made = smelted(player, station, new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.parse(input))));

            int waiting = inputSlot.getItem().getCount();
            int planned = Math.min(Math.min(count, made.getMaxStackSize() - waiting), countItems(player).getOrDefault(input, 0));
            // Blast furnaces and smokers cook and burn twice as fast, so a fuel item does the same number of items everywhere.
            double uncovered = waiting + planned - burnTicks(player, fuelSlot.getItem()) / 200.0 * fuelSlot.getItem().getCount();
            if (uncovered > 0) {
                String fuel = chooseFuel(player, fuelName, fuelSlot.getItem()); // may fail, so before anything is moved
                if (fuel != null) {
                    double itemsPerFuel = burnTicks(player, new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.parse(fuel)))) / 200.0;
                    int added = InventoryTools.move(player, fuel, (int) Math.ceil(uncovered / itemsPerFuel), fuelSlot);
                    if (added > 0) out.addProperty("fuelAdded", fuel + " x" + added);
                    uncovered -= added * itemsPerFuel;
                }
            }
            int withoutFuel = (int) Math.ceil(Math.max(0, uncovered));
            if (withoutFuel > 0) {
                out.addProperty("warning", "The fuel does not last for about " + withoutFuel + " of the items.");
            }
            int inserted = InventoryTools.move(player, input, planned, inputSlot);
            out.addProperty("input", input);
            out.addProperty("inserted", inserted);
            player.inventoryMenu.broadcastChanges();
            int results = Math.max(0, waiting + inserted - withoutFuel) * made.getCount();
            return Math.min(made.getMaxStackSize(), menu.getSlot(AbstractFurnaceMenu.RESULT_SLOT).getItem().getCount() + results);
        } finally {
            menu.removed(player);
        }
    }

    private static int burnTicks(ServerPlayer player, ItemStack fuel) {
        return player.level().fuelValues().burnDuration(fuel);
    }

    /** @param loaded what is in the fuel slot already; only more of the same fits there */
    private static String chooseFuel(ServerPlayer player, String wanted, ItemStack loaded) {
        List<ItemStack> carried = player.getInventory().getNonEquipmentItems().stream()
                .filter(stack -> burnTicks(player, stack) > 0 && (loaded.isEmpty() || stack.is(loaded.getItem()))).toList();
        if (wanted != null && !wanted.isBlank()) {
            return carried.stream().map(ToolSet::itemId).filter(withNamespace(wanted)::equals).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Cannot use this as fuel (not carried, not burnable, or the furnace holds another fuel): " + wanted));
        }
        if (!loaded.isEmpty()) return carried.isEmpty() ? null : itemId(carried.getFirst());
        for (var item : List.of(Items.COAL, Items.CHARCOAL, Items.DRIED_KELP_BLOCK, Items.COAL_BLOCK)) {
            if (carried.stream().anyMatch(stack -> stack.is(item))) return BuiltInRegistries.ITEM.getKey(item).toString();
        }
        return carried.stream().filter(stack -> stack.is(ItemTags.PLANKS)).map(ToolSet::itemId).findFirst().orElseThrow(() ->
                new IllegalArgumentException("The player has no coal, charcoal, dried kelp blocks, coal blocks or planks to burn. Name another fuel with 'fuel'."));
    }
}
