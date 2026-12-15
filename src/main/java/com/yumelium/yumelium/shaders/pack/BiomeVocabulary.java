package com.yumelium.yumelium.shaders.pack;

import net.minecraft.util.ResourceLocation;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeBeach;
import net.minecraft.world.biome.BiomeDesert;
import net.minecraft.world.biome.BiomeEnd;
import net.minecraft.world.biome.BiomeForest;
import net.minecraft.world.biome.BiomeHell;
import net.minecraft.world.biome.BiomeHills;
import net.minecraft.world.biome.BiomeJungle;
import net.minecraft.world.biome.BiomeMesa;
import net.minecraft.world.biome.BiomeMushroomIsland;
import net.minecraft.world.biome.BiomeOcean;
import net.minecraft.world.biome.BiomePlains;
import net.minecraft.world.biome.BiomeRiver;
import net.minecraft.world.biome.BiomeSavanna;
import net.minecraft.world.biome.BiomeSnow;
import net.minecraft.world.biome.BiomeSwamp;
import net.minecraft.world.biome.BiomeTaiga;
import net.minecraftforge.common.BiomeDictionary;

import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The biome half of the custom-uniform vocabulary on a 1.12.2 host: what {@code biome_category} and
 * {@code biome_precipitation} evaluate to, and the {@code BIOME_*} / {@code CAT_*} / {@code PPT_*} constants pack
 * expressions compare them (and {@code biome}) against.
 *
 * <p>Modern packs write {@code in(biome, BIOME_BADLANDS, ...)} and {@code biome_category == CAT_FOREST}. Neither the
 * modern biome names nor biome categories (a 1.16–1.18 concept that Iris keeps emulating) exist in 1.12.2, so both
 * are mapped here: every vanilla 1.12.2 biome answers to the names it was later given, and every biome is sorted
 * into the category its modern counterpart has.</p>
 */
public final class BiomeVocabulary {

    private BiomeVocabulary() {
    }

    /** Category names in Iris's order; the index is the value of {@code biome_category} and of {@code CAT_<NAME>}. */
    private static final String[] CATEGORIES = {
            "NONE", "TAIGA", "EXTREME_HILLS", "JUNGLE", "MESA", "PLAINS", "SAVANNA", "ICY", "THE_END", "BEACH",
            "FOREST", "OCEAN", "DESERT", "RIVER", "SWAMP", "MUSHROOM", "NETHER", "MOUNTAIN", "UNDERGROUND",
    };

    private static final int CAT_NONE = 0, CAT_TAIGA = 1, CAT_EXTREME_HILLS = 2, CAT_JUNGLE = 3, CAT_MESA = 4,
            CAT_PLAINS = 5, CAT_SAVANNA = 6, CAT_ICY = 7, CAT_THE_END = 8, CAT_BEACH = 9, CAT_FOREST = 10,
            CAT_OCEAN = 11, CAT_DESERT = 12, CAT_RIVER = 13, CAT_SWAMP = 14, CAT_MUSHROOM = 15, CAT_NETHER = 16;

    /** {@code biome_precipitation} values ({@code PPT_NONE} / {@code PPT_RAIN} / {@code PPT_SNOW}). */
    public static final int PPT_NONE = 0, PPT_RAIN = 1, PPT_SNOW = 2;

    /**
     * 1.12.2 registry path → the names the same biome carries in later versions (1.13–1.17, then the 1.18 renames).
     * The biome's own 1.12.2 path is registered separately, so only the names that DIFFER are listed.
     */
    private static final String[][] MODERN_NAMES = {
            {"extreme_hills", "MOUNTAINS", "WINDSWEPT_HILLS"},
            {"swampland", "SWAMP"},
            {"hell", "NETHER", "NETHER_WASTES"},
            {"sky", "THE_END"},
            {"ice_flats", "SNOWY_TUNDRA", "SNOWY_PLAINS"},
            {"ice_mountains", "SNOWY_MOUNTAINS"},
            {"mushroom_island", "MUSHROOM_FIELDS"},
            {"mushroom_island_shore", "MUSHROOM_FIELD_SHORE"},
            {"beaches", "BEACH"},
            {"forest_hills", "WOODED_HILLS"},
            {"smaller_extreme_hills", "MOUNTAIN_EDGE"},
            {"jungle_edge", "SPARSE_JUNGLE"},
            {"stone_beach", "STONE_SHORE", "STONY_SHORE"},
            {"cold_beach", "SNOWY_BEACH"},
            {"roofed_forest", "DARK_FOREST"},
            {"taiga_cold", "SNOWY_TAIGA"},
            {"taiga_cold_hills", "SNOWY_TAIGA_HILLS"},
            {"redwood_taiga", "GIANT_TREE_TAIGA", "OLD_GROWTH_PINE_TAIGA"},
            {"redwood_taiga_hills", "GIANT_TREE_TAIGA_HILLS"},
            {"extreme_hills_with_trees", "WOODED_MOUNTAINS", "WINDSWEPT_FOREST"},
            {"savanna_rock", "SAVANNA_PLATEAU"},
            {"mesa", "BADLANDS"},
            {"mesa_rock", "WOODED_BADLANDS_PLATEAU", "WOODED_BADLANDS"},
            {"mesa_clear_rock", "BADLANDS_PLATEAU"},
            {"void", "THE_VOID"},
            {"mutated_plains", "SUNFLOWER_PLAINS"},
            {"mutated_desert", "DESERT_LAKES"},
            {"mutated_extreme_hills", "GRAVELLY_MOUNTAINS", "WINDSWEPT_GRAVELLY_HILLS"},
            {"mutated_forest", "FLOWER_FOREST"},
            {"mutated_taiga", "TAIGA_MOUNTAINS"},
            {"mutated_swampland", "SWAMP_HILLS"},
            {"mutated_ice_flats", "ICE_SPIKES"},
            {"mutated_jungle", "MODIFIED_JUNGLE"},
            {"mutated_jungle_edge", "MODIFIED_JUNGLE_EDGE"},
            {"mutated_birch_forest", "TALL_BIRCH_FOREST", "OLD_GROWTH_BIRCH_FOREST"},
            {"mutated_birch_forest_hills", "TALL_BIRCH_HILLS"},
            {"mutated_roofed_forest", "DARK_FOREST_HILLS"},
            {"mutated_taiga_cold", "SNOWY_TAIGA_MOUNTAINS"},
            {"mutated_redwood_taiga", "GIANT_SPRUCE_TAIGA", "OLD_GROWTH_SPRUCE_TAIGA"},
            {"mutated_redwood_taiga_hills", "GIANT_SPRUCE_TAIGA_HILLS"},
            {"mutated_extreme_hills_with_trees", "MODIFIED_GRAVELLY_MOUNTAINS"},
            {"mutated_savanna", "SHATTERED_SAVANNA", "WINDSWEPT_SAVANNA"},
            {"mutated_savanna_rock", "SHATTERED_SAVANNA_PLATEAU"},
            {"mutated_mesa", "ERODED_BADLANDS"},
            {"mutated_mesa_rock", "MODIFIED_WOODED_BADLANDS_PLATEAU"},
            {"mutated_mesa_clear_rock", "MODIFIED_BADLANDS_PLATEAU"},
    };

    private static final Map<Biome, Integer> CATEGORY_CACHE = new IdentityHashMap<>();

    /**
     * Registers the constants: {@code CAT_*}, {@code PPT_*}, and one {@code BIOME_<PATH>} per registered biome (its
     * registry id — the value {@code biome} takes), plus the modern aliases of the vanilla ones. Biomes are read
     * from the live registry rather than a number table, so the constants agree with {@code Biome.getIdForBiome}
     * at the moment of the call. That moment matters for MOD biomes: Forge re-injects each save's / server's id
     * snapshot on join, so the caller re-runs this whenever the world changes (vanilla ids never move). Idempotent;
     * call on the client thread once the registries are frozen (any pack load is late enough).
     */
    public static void registerConstants(CustomUniforms.Inputs in) {
        for (int i = 0; i < CATEGORIES.length; i++) {
            in.set("CAT_" + CATEGORIES[i], (float) i);
        }
        in.set("PPT_NONE", (float) PPT_NONE);
        in.set("PPT_RAIN", (float) PPT_RAIN);
        in.set("PPT_SNOW", (float) PPT_SNOW);
        // The namespace is dropped from the name (as Iris does), so two biomes can claim one constant. Vanilla wins:
        // mods first, then minecraft — registry order alone would not do it, mod biomes often sit in the id gaps
        // BELOW the vanilla mutated range.
        for (int pass = 0; pass < 2; pass++) {
            for (Biome biome : Biome.REGISTRY) {
                ResourceLocation name = Biome.REGISTRY.getNameForObject(biome);
                if (name != null && "minecraft".equals(name.getNamespace()) == (pass == 1)) {
                    in.set("BIOME_" + constantName(name.getPath()), (float) Biome.getIdForBiome(biome));
                }
            }
        }
        // Modern names last: should a mod's biome path collide with one, the vanilla meaning wins.
        for (String[] row : MODERN_NAMES) {
            Biome biome = Biome.REGISTRY.getObject(new ResourceLocation("minecraft", row[0]));
            if (biome == null) {
                continue;
            }
            float id = (float) Biome.getIdForBiome(biome);
            for (int i = 1; i < row.length; i++) {
                in.set("BIOME_" + row[i], id);
            }
        }
    }

    private static String constantName(String path) {
        StringBuilder sb = new StringBuilder(path.length());
        for (int i = 0; i < path.length(); i++) {
            char ch = Character.toUpperCase(path.charAt(i));
            sb.append((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') ? ch : '_');
        }
        return sb.toString().toUpperCase(Locale.ROOT);
    }

    /** @return {@code biome_precipitation} for this biome — the same test the pipeline's inRainy/inSnowy/inDry use. */
    public static int precipitation(Biome biome) {
        if (biome.isSnowyBiome()) {
            return PPT_SNOW;
        }
        return biome.canRain() ? PPT_RAIN : PPT_NONE;
    }

    /** @return {@code biome_category} for this biome (cached per biome; client thread only). */
    public static int category(Biome biome) {
        Integer cached = CATEGORY_CACHE.get(biome);
        if (cached == null) {
            cached = classify(biome);
            CATEGORY_CACHE.put(biome, cached);
        }
        return cached;
    }

    /** {@link #fromDictionary}'s "the dictionary has no opinion" — distinct from CAT_NONE, which is an answer. */
    private static final int UNDECIDED = -1;

    private static int classify(Biome biome) {
        ResourceLocation name = biome.getRegistryName();
        if (name == null || !"minecraft".equals(name.getNamespace())) {
            // A mod's biome: its Forge dictionary types say what it IS more reliably than which vanilla class the
            // author happened to extend. Fall through to the class only when the dictionary is silent.
            int byType = fromDictionary(biome);
            if (byType != UNDECIDED) {
                return byType;
            }
        }
        return fromClass(biome);
    }

    /** Vanilla biome class → the category its modern counterpart has. Mutated variants extend their base class. */
    private static int fromClass(Biome biome) {
        if (biome instanceof BiomeOcean) return CAT_OCEAN;           // ocean, deep_ocean, frozen_ocean
        if (biome instanceof BiomePlains) return CAT_PLAINS;
        if (biome instanceof BiomeDesert) return CAT_DESERT;
        if (biome instanceof BiomeHills) return CAT_EXTREME_HILLS;
        if (biome instanceof BiomeForest) return CAT_FOREST;         // forest, birch, roofed, flower (+ mutated)
        if (biome instanceof BiomeTaiga) return CAT_TAIGA;           // incl. the cold and redwood taigas
        if (biome instanceof BiomeSwamp) return CAT_SWAMP;
        if (biome instanceof BiomeRiver) return CAT_RIVER;           // river, frozen_river
        if (biome instanceof BiomeHell) return CAT_NETHER;
        if (biome instanceof BiomeEnd) return CAT_THE_END;
        if (biome instanceof BiomeSnow) return CAT_ICY;              // ice_flats, ice_mountains, ice spikes
        if (biome instanceof BiomeMushroomIsland) return CAT_MUSHROOM;
        if (biome instanceof BiomeBeach) return CAT_BEACH;           // beaches, cold_beach
        if (biome instanceof BiomeJungle) return CAT_JUNGLE;
        if (biome instanceof BiomeSavanna) return CAT_SAVANNA;
        if (biome instanceof BiomeMesa) return CAT_MESA;
        return CAT_NONE;                                             // stone_beach and void are NONE in modern MC too
    }

    /**
     * Forge dictionary types → category, most decisive type first: dimension, then what the place physically is
     * (water, shore, swamp), then its vegetation and climate. A biome usually carries several types (a snowy pine
     * forest is CONIFEROUS + SNOWY + COLD + FOREST), so the order is the mapping.
     */
    private static int fromDictionary(Biome biome) {
        try {
            if (has(biome, BiomeDictionary.Type.NETHER)) return CAT_NETHER;
            if (has(biome, BiomeDictionary.Type.END)) return CAT_THE_END;
            if (has(biome, BiomeDictionary.Type.VOID)) return CAT_NONE;
            if (has(biome, BiomeDictionary.Type.MUSHROOM)) return CAT_MUSHROOM;
            if (has(biome, BiomeDictionary.Type.OCEAN)) return CAT_OCEAN;
            if (has(biome, BiomeDictionary.Type.RIVER)) return CAT_RIVER;
            if (has(biome, BiomeDictionary.Type.BEACH)) return CAT_BEACH;
            if (has(biome, BiomeDictionary.Type.SWAMP)) return CAT_SWAMP;
            if (has(biome, BiomeDictionary.Type.JUNGLE)) return CAT_JUNGLE;
            if (has(biome, BiomeDictionary.Type.MESA)) return CAT_MESA;
            if (has(biome, BiomeDictionary.Type.SAVANNA)) return CAT_SAVANNA;
            if (has(biome, BiomeDictionary.Type.SANDY)
                    && (has(biome, BiomeDictionary.Type.HOT) || has(biome, BiomeDictionary.Type.DRY))) {
                return CAT_DESERT;
            }
            if (has(biome, BiomeDictionary.Type.CONIFEROUS)) return CAT_TAIGA;   // snowy taigas stay TAIGA, as in 1.16
            if (has(biome, BiomeDictionary.Type.SNOWY)) return CAT_ICY;
            if (has(biome, BiomeDictionary.Type.MOUNTAIN)) return CAT_EXTREME_HILLS;
            if (has(biome, BiomeDictionary.Type.FOREST)) return CAT_FOREST;
            if (has(biome, BiomeDictionary.Type.PLAINS)) return CAT_PLAINS;
        } catch (Throwable ignored) {
            // A mod's biome is free to be strange; let the class decide.
        }
        return UNDECIDED;
    }

    private static boolean has(Biome biome, BiomeDictionary.Type type) {
        return BiomeDictionary.hasType(biome, type);
    }
}
