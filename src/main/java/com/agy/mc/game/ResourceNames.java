package com.agy.mc.game;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Turns what an agent asks for ("wood", "raw_iron", "#minecraft:logs") into the blocks to break for it. */
public final class ResourceNames {
    /** Things that come from blocks with a different name. Ores follow a rule and are not listed. */
    private static final Map<String, List<String>> SOURCES = Map.ofEntries(
            Map.entry("wood", List.of("#logs")),
            Map.entry("log", List.of("#logs")),
            Map.entry("logs", List.of("#logs")),
            Map.entry("cobblestone", List.of("stone", "cobblestone")),
            Map.entry("cobbled_deepslate", List.of("deepslate", "cobbled_deepslate")),
            Map.entry("dirt", List.of("dirt", "grass_block")),
            Map.entry("flint", List.of("gravel")),
            Map.entry("clay_ball", List.of("clay")),
            Map.entry("quartz", List.of("nether_quartz_ore")),
            Map.entry("lapis_lazuli", List.of("lapis_ore", "deepslate_lapis_ore")),
            Map.entry("glowstone_dust", List.of("glowstone")),
            Map.entry("amethyst_shard", List.of("amethyst_cluster")),
            Map.entry("netherite_scrap", List.of("ancient_debris")),
            Map.entry("snowball", List.of("snow", "snow_block")),
            Map.entry("wheat_seeds", List.of("short_grass")));

    private ResourceNames() {}

    /** Block ids and #tags that may give the resource. Some of them may not exist. */
    static List<String> candidates(String name) {
        String clean = name.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        String path = clean.replaceFirst("^minecraft:", "");
        if (SOURCES.containsKey(path)) return SOURCES.get(path);
        if (path.startsWith("#") || path.contains(":")) return List.of(path);
        Set<String> found = new LinkedHashSet<>();
        found.add(path);
        String metal = path.replaceFirst("^raw_", "").replaceFirst("_ingot$", "").replaceFirst("_ore$", "").replaceFirst("^deepslate_", "");
        found.add(metal + "_ore");
        found.add("deepslate_" + metal + "_ore");
        return List.copyOf(found);
    }

    /** @throws IllegalArgumentException if no block gives one of the names */
    public static List<Block> blocksFor(List<String> names) {
        Set<Block> blocks = new LinkedHashSet<>();
        for (String name : names) {
            int before = blocks.size();
            for (String candidate : candidates(name)) {
                Identifier id = Identifier.tryParse(candidate.startsWith("#") ? candidate.substring(1) : candidate);
                if (id == null) continue;
                if (candidate.startsWith("#")) {
                    BuiltInRegistries.BLOCK.getTagOrEmpty(TagKey.create(Registries.BLOCK, id)).forEach((Holder<Block> block) -> blocks.add(block.value()));
                } else {
                    BuiltInRegistries.BLOCK.getOptional(id).ifPresent(blocks::add);
                }
            }
            if (blocks.size() == before) {
                throw new IllegalArgumentException("No block to mine for '" + name + "'. Use a block ID such as minecraft:iron_ore, or a tag such as #minecraft:logs.");
            }
        }
        return List.copyOf(blocks);
    }
}
