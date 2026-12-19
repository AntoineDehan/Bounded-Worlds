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
 * Y-independent column leaves.
 *
 * With w = factor, s = +1 (raise) / −1 (carve) and gap = ramp − v:
 * {@code v + w·fade·(max(v, ramp) − v) = v + w·fade·max(0, gap)} for raise and
 * {@code v + w·fade·(min(v, ramp) − v) = v − w·fade·max(0, −gap)} for carve,
 * i.e. {@code v + w·fade·s·max(0, s·gap)} for both.
 *
 * Vanilla mul() skips its second argument when the first is 0, and the
 * weight comes first: outside zones, in other dimensions or with shaping
 * disabled, the cost is one cached column read per block.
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
        DensityFunction sign = column(owner, Kind.SIGN);

        // smoothstep(clampedMap(y, 20, 35, 0, 1)) = t²·(3 − 2t)
        DensityFunction t = DensityFunctions.yClampedGradient(FADE_BOTTOM_Y, FADE_TOP_Y, 0.0, 1.0);
        DensityFunction depthFade = DensityFunctions.mul(
                DensityFunctions.mul(t, t),
                DensityFunctions.add(DensityFunctions.constant(3.0),
                        DensityFunctions.mul(DensityFunctions.constant(-2.0), t)));

        // ramp = clamp((targetY − y)·0.1, −2, 2)
        DensityFunction ramp = DensityFunctions.add(
                DensityFunctions.mul(DensityFunctions.constant(SLOPE_PER_BLOCK), column(owner, Kind.TARGET_Y)),
                DensityFunctions.yClampedGradient(GRADIENT_MIN_Y, GRADIENT_MAX_Y,
                        -SLOPE_PER_BLOCK * GRADIENT_MIN_Y, -SLOPE_PER_BLOCK * GRADIENT_MAX_Y)
        ).clamp(-MAX_ABS_DENSITY, MAX_ABS_DENSITY);

        DensityFunction gap = DensityFunctions.add(ramp, DensityFunctions.mul(DensityFunctions.constant(-1.0), value));
        DensityFunction delta = DensityFunctions.mul(sign,
                DensityFunctions.max(DensityFunctions.zero(), DensityFunctions.mul(sign, gap)));

        // Weight first, then depthFade (0 below Y=20): each mul skips the rest when 0
        return DensityFunctions.add(value,
                DensityFunctions.mul(column(owner, Kind.WEIGHT), DensityFunctions.mul(depthFade, delta)));
    }

    private static DensityFunction column(Object owner, Kind kind) {
        // cache2d lets column-wise evaluators (Bye-Pregen) reuse the value down
        // the column; per-block evaluation is served by ColumnValue's own cache
        return DensityFunctions.cache2d(new ColumnValue(owner, kind, false));
    }

    enum Kind { WEIGHT, SIGN, TARGET_Y }

    /**
     * Y-independent per-column lookup of the zone shaping. Contains no
     * interpolated() marker, so density compilers can bind it as a leaf.
     *
     * Vanilla's Cache2D only remembers the last column, and NoiseChunk walks
     * Z innermost, so it misses on nearly every block. Each per-chunk copy
     * made by mapAll therefore keeps a 16×16 cache, so the zone lookup runs
     * once per column instead of once per block. The shared root instance has
     * no cache. Entries are immutable and published by a single reference
     * write, so a copy shared across threads stays correct.
     *
     * The cache array is only allocated on the first read: outside zones the
     * weight is 0 and mul() never evaluates the sign and target leaves, and a
     * NoiseChunk also maps router copies it never evaluates, so most copies
     * never need one.
     */
    static final class ColumnValue implements DensityFunction.SimpleFunction {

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

        private record Entry(int x, int z, double value) {}

        private final Object owner;
        private final Kind kind;
        private final boolean cached;
        // Lazily allocated, see class comment. Racing threads may each allocate
        // one: the loser's entries are simply looked up again
        private Entry[] cache;

        ColumnValue(Object owner, Kind kind, boolean cached) {
            this.owner = owner;
            this.kind = kind;
            this.cached = cached;
        }

        @Override
        public double compute(FunctionContext context) {
            int x = context.blockX();
            int z = context.blockZ();
            if (!cached) return lookup(x, z);
            Entry[] cache = this.cache;
            if (cache == null) {
                cache = new Entry[256];
                this.cache = cache;
            }
            int slot = ((x & 15) << 4) | (z & 15);
            Entry entry = cache[slot];
            if (entry != null && entry.x == x && entry.z == z) return entry.value;
            double value = lookup(x, z);
            cache[slot] = new Entry(x, z, value);
            return value;
        }

        private double lookup(int x, int z) {
            if (!ForcedBiomeZoneManager.isTerrainShapingActive(owner)) return 0.0;
            ForcedBiomeZoneManager.TerrainShape shape = ForcedBiomeZoneManager.getTerrainShapeAt(owner, x, z);
            if (shape == null) return 0.0;
            return switch (kind) {
                case WEIGHT -> shape.factor();
                case SIGN -> shape.mode() == ForcedBiomeZone.TerrainShaping.CARVE_BASIN ? -1.0 : 1.0;
                case TARGET_Y -> shape.mode().targetSurfaceY() + HILL_AMPLITUDE * ForcedBiomeZone.sampleNoise(
                        x + HILL_NOISE_OFFSET_X, z + HILL_NOISE_OFFSET_Z, HILL_NOISE_SCALE_RADIUS);
            };
        }

        @Override
        public DensityFunction mapAll(Visitor visitor) {
            // Called once per NoiseChunk: give each chunk its own column cache
            return visitor.apply(new ColumnValue(owner, kind, true));
        }

        @Override
        public double minValue() {
            return switch (kind) {
                case WEIGHT -> 0.0;
                case SIGN -> -1.0;
                case TARGET_Y -> TARGET_Y_MIN;
            };
        }

        @Override
        public double maxValue() {
            return switch (kind) {
                case WEIGHT, SIGN -> 1.0;
                case TARGET_Y -> TARGET_Y_MAX;
            };
        }

        @Override
        public KeyDispatchDataCodec<? extends DensityFunction> codec() {
            // Never serialized — created at runtime, after deserialization
            return KeyDispatchDataCodec.of(MapCodec.unit(this));
        }
    }
}
