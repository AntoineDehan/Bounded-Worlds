package net.denlille.bounded_worlds.biome;

import com.mojang.serialization.MapCodec;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;

/**
 * Reshapes the overworld's terrain density functions (finalDensity and
 * initialDensityWithoutJaggedness) inside forced zones whose natural terrain
 * doesn't fit the biome:
 *
 * - RAISE_ISLAND: one-sided max() against an upward ramp — the ocean floor
 *   rises to just above sea level (a forced mushroom island actually emerges)
 *   while existing terrain above the target is left untouched.
 * - CARVE_BASIN: one-sided min() — land is carved down to an ocean floor,
 *   existing deeper spots are kept.
 *
 * The effect blends over the zone's halo (same edge geometry as the climate
 * morphing) and fades out below Y~35 so deep caves stay vanilla.
 *
 * The wrapper is built only from vanilla density operators so density
 * compilers (Bye-Pregen) can still see and compile the wrapped tree, including
 * its interpolated() markers. A custom opaque root node made Bye-Pregen give
 * up on compiling finalDensity entirely. The only custom nodes are
 * Y-independent column lookups (leaves, cached per column by cache2d).
 *
 * With w = factor·fade(y) and gap = ramp − v, the original
 * {@code v + w·(max(v, ramp) − v)} equals {@code v + w·max(0, gap)} (raise) and
 * {@code v + w·(min(v, ramp) − v)} equals {@code v + w·min(0, gap)} (carve).
 * Outside zones, in other dimensions, or with shaping disabled, both weights
 * are 0 and vanilla's mul() skips its second argument, so gap is never computed.
 */
public final class ZoneTerrainShaper {

    // Density ramp: strong enough to dominate vanilla density near the surface
    private static final double SLOPE_PER_BLOCK = 0.1;
    private static final double MAX_ABS_DENSITY = 2.0;
    // Shaping fades to zero between these Y levels so deep caves survive
    private static final int FADE_BOTTOM_Y = 20;
    private static final int FADE_TOP_Y = 35;
    // Gentle rolling hills on the reshaped surface instead of a flat plateau:
    // deterministic value noise, ~55-block features, up to ±8 blocks of relief
    // (dips below sea level become small coves on raised islands)
    private static final double HILL_NOISE_SCALE_RADIUS = 220.0;
    private static final double HILL_AMPLITUDE = 8.0;
    private static final int HILL_NOISE_OFFSET_X = 7241;
    private static final int HILL_NOISE_OFFSET_Z = -3937;
    // Range of the -0.1·y gradient: far beyond any world height so it never clamps
    private static final int GRADIENT_MIN_Y = -4064;
    private static final int GRADIENT_MAX_Y = 4064;

    private ZoneTerrainShaper() {
    }

    /**
     * @param owner identity of the owning RandomState — shaping only applies
     *              when it belongs to a dimension with shaping zones
     */
    public static DensityFunction wrap(DensityFunction wrapped, Object owner) {
        DensityFunction value = DensityFunctions.cacheOnce(wrapped);

        // smoothstep(clampedMap(y, 20, 35, 0, 1)) = t²·(3 − 2t)
        DensityFunction t = DensityFunctions.yClampedGradient(FADE_BOTTOM_Y, FADE_TOP_Y, 0.0, 1.0);
        DensityFunction depthFade = DensityFunctions.mul(
                DensityFunctions.mul(t, t),
                DensityFunctions.add(DensityFunctions.constant(3.0),
                        DensityFunctions.mul(DensityFunctions.constant(-2.0), t)));

        // Column weight first: mul() skips its second argument when the first is 0
        DensityFunction raiseWeight = DensityFunctions.mul(column(owner, Kind.RAISE_FACTOR), depthFade);
        DensityFunction carveWeight = DensityFunctions.mul(column(owner, Kind.CARVE_FACTOR), depthFade);

        // ramp = clamp((targetY − y)·0.1, −2, 2)
        DensityFunction ramp = DensityFunctions.add(
                DensityFunctions.mul(DensityFunctions.constant(SLOPE_PER_BLOCK), column(owner, Kind.TARGET_Y)),
                DensityFunctions.yClampedGradient(GRADIENT_MIN_Y, GRADIENT_MAX_Y,
                        -SLOPE_PER_BLOCK * GRADIENT_MIN_Y, -SLOPE_PER_BLOCK * GRADIENT_MAX_Y)
        ).clamp(-MAX_ABS_DENSITY, MAX_ABS_DENSITY);

        DensityFunction gap = DensityFunctions.add(ramp, DensityFunctions.mul(DensityFunctions.constant(-1.0), value));

        return DensityFunctions.add(value, DensityFunctions.add(
                DensityFunctions.mul(raiseWeight, DensityFunctions.max(DensityFunctions.zero(), gap)),
                DensityFunctions.mul(carveWeight, DensityFunctions.min(DensityFunctions.zero(), gap))));
    }

    private static DensityFunction column(Object owner, Kind kind) {
        return DensityFunctions.cache2d(new ColumnValue(owner, kind));
    }

    enum Kind { TARGET_Y, RAISE_FACTOR, CARVE_FACTOR }

    /**
     * Y-independent per-column lookup of the zone shaping. Contains no
     * interpolated() marker, so density compilers can bind it as a leaf.
     * Being a record, equality is by owner identity (RandomState) + kind,
     * which is what NoiseChunk cache keys need.
     */
    record ColumnValue(Object owner, Kind kind) implements DensityFunction.SimpleFunction {

        // Bounds must be true: vanilla min()/max() use them to skip work
        private static final double TARGET_Y_MIN;
        private static final double TARGET_Y_MAX;

        static {
            double lowest = 0.0; // value outside zones
            double highest = 0.0;
            for (ForcedBiomeZone.TerrainShaping mode : ForcedBiomeZone.TerrainShaping.values()) {
                if (mode == ForcedBiomeZone.TerrainShaping.NONE) continue;
                lowest = Math.min(lowest, mode.targetSurfaceY() - HILL_AMPLITUDE);
                highest = Math.max(highest, mode.targetSurfaceY() + HILL_AMPLITUDE);
            }
            TARGET_Y_MIN = lowest;
            TARGET_Y_MAX = highest;
        }

        @Override
        public double compute(FunctionContext context) {
            if (!ForcedBiomeZoneManager.isTerrainShapingActive(owner)) return 0.0;
            ForcedBiomeZoneManager.TerrainShape shape =
                    ForcedBiomeZoneManager.getTerrainShapeAt(owner, context.blockX(), context.blockZ());
            if (shape == null) return 0.0;
            return switch (kind) {
                case TARGET_Y -> shape.mode().targetSurfaceY() + HILL_AMPLITUDE * ForcedBiomeZone.sampleNoise(
                        context.blockX() + HILL_NOISE_OFFSET_X, context.blockZ() + HILL_NOISE_OFFSET_Z,
                        HILL_NOISE_SCALE_RADIUS);
                case RAISE_FACTOR -> shape.mode() == ForcedBiomeZone.TerrainShaping.RAISE_ISLAND ? shape.factor() : 0.0;
                case CARVE_FACTOR -> shape.mode() == ForcedBiomeZone.TerrainShaping.CARVE_BASIN ? shape.factor() : 0.0;
            };
        }

        @Override
        public double minValue() {
            return kind == Kind.TARGET_Y ? TARGET_Y_MIN : 0.0;
        }

        @Override
        public double maxValue() {
            return kind == Kind.TARGET_Y ? TARGET_Y_MAX : 1.0;
        }

        @Override
        public KeyDispatchDataCodec<? extends DensityFunction> codec() {
            // Never serialized — created at runtime, after deserialization
            return KeyDispatchDataCodec.of(MapCodec.unit(this));
        }
    }
}
