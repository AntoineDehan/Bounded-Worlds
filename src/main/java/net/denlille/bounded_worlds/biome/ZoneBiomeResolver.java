package net.denlille.bounded_worlds.biome;

import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;

import javax.annotation.Nullable;

/**
 * Routes a chunk's biome fill through the mod's biome and climate overrides.
 *
 * Vanilla fills chunk biomes with a fresh per-chunk Climate.Sampler
 * (NoiseChunk.cachedClimateSampler), so ClimateSamplerMixin's identity lookup
 * never matched it: climate morphing and the directional bias only ever
 * reached RandomState.sampler() users (scans, /locate), not generated chunks.
 * This resolver marks the dimension for the current thread while the biome
 * source samples, and ClimateSamplerMixin falls back to that mark.
 *
 * It also keeps Bye-Pregen's compiled biome fill out of affected chunks: that
 * fill reads the biome source's parameter list directly (bypassing
 * getNoiseBiome and Climate.Sampler.sample) and only runs when the resolver is
 * the biome source itself. A wrapper makes it fall back to vanilla's
 * fillBiomesFromNoise for those chunks; unaffected chunks keep the fast path.
 */
public final class ZoneBiomeResolver implements BiomeResolver {

    private static final ThreadLocal<ForcedBiomeZoneManager.DimensionEntry> CURRENT = new ThreadLocal<>();

    private final BiomeResolver delegate;
    private final ForcedBiomeZoneManager.DimensionEntry entry;

    private ZoneBiomeResolver(BiomeResolver delegate, ForcedBiomeZoneManager.DimensionEntry entry) {
        this.delegate = delegate;
        this.entry = entry;
    }

    /**
     * The resolver to fill this chunk's biomes with: a wrapper when the
     * resolver is a registered dimension's biome source and an override may
     * apply in the chunk, otherwise the resolver unchanged.
     */
    public static BiomeResolver wrapIfNeeded(BiomeResolver resolver, ChunkPos pos) {
        ForcedBiomeZoneManager.DimensionEntry entry = ForcedBiomeZoneManager.entryForBiomeSource(resolver);
        if (entry == null) return resolver;
        if (!ForcedBiomeZoneManager.mayAffectBiomes(entry,
                pos.getMinBlockX(), pos.getMinBlockZ(), pos.getMaxBlockX(), pos.getMaxBlockZ())) {
            return resolver;
        }
        return new ZoneBiomeResolver(resolver, entry);
    }

    /** The dimension whose chunk biomes this thread is filling, or null. */
    @Nullable
    public static ForcedBiomeZoneManager.DimensionEntry currentEntry() {
        return CURRENT.get();
    }

    @Override
    public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler sampler) {
        ForcedBiomeZoneManager.DimensionEntry previous = CURRENT.get();
        CURRENT.set(entry);
        try {
            return delegate.getNoiseBiome(x, y, z, sampler);
        } finally {
            CURRENT.set(previous);
        }
    }
}
