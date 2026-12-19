package net.denlille.bounded_worlds.biome;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;

/**
 * Represents a forced biome zone with organic circular shape.
 * Immutable — safe to read from worldgen threads.
 */
public final class ForcedBiomeZone {

    /**
     * How the terrain inside the zone is reshaped when it doesn't match the
     * biome (a land biome placed over ocean, or an ocean biome over land).
     * NONE = the terrain already fits, leave it alone.
     */
    public enum TerrainShaping {
        NONE(0),
        // Raise the floor to just above sea level — existing hills are kept
        RAISE_ISLAND(67),
        // Carve down to an ocean floor — existing deeper spots are kept
        CARVE_BASIN(42);

        private final int targetSurfaceY;

        TerrainShaping(int targetSurfaceY) {
            this.targetSurfaceY = targetSurfaceY;
        }

        public int targetSurfaceY() {
            return targetSurfaceY;
        }
    }

    // Noise distorts the circular boundary by ±20% of the radius
    private static final double NOISE_AMPLITUDE = 0.2;
    // Base halo around the zone (terrain shaping blend, and the climate halo's minimum)
    private static final double MIN_HALO_WIDTH = 24.0;
    private static final double MAX_HALO_WIDTH = 64.0;
    private static final double HALO_FRACTION = 0.4;
    // Climate halo widens with the temperature/humidity gap between the zone's
    // target and its surroundings, so a large gap steps through vanilla's
    // intermediate bands (taiga, snowy plains…) instead of jumping. Vanilla
    // temperature bands are ~0.3-0.35 wide: 160 blocks per unit ≈ 50 blocks per band.
    private static final double CLIMATE_HALO_PER_UNIT = 160.0;
    private static final double MAX_CLIMATE_HALO_WIDTH = 224.0;

    private final int centerX;
    private final int centerZ;
    private final int size;
    private final Holder<Biome> biome;
    private final String description;
    // Climate values the halo morphs toward; null = hard-override-only zone
    @javax.annotation.Nullable
    private final ZoneClimateTarget climateTarget;
    private final TerrainShaping terrainShaping;

    // Pre-computed derived values for hot-path performance
    private final double radius;
    private final double haloWidth;
    private final double climateHaloWidth;
    private final double maxPossibleRadiusSq;
    private final double morphMaxRadiusSq;
    private final double minPossibleRadiusSq;
    // Zone-specific noise offsets for visual variety between zones
    private final int noiseOffsetX;
    private final int noiseOffsetZ;

    public ForcedBiomeZone(int centerX, int centerZ, int size, Holder<Biome> biome, String description) {
        this(centerX, centerZ, size, biome, description, null, TerrainShaping.NONE);
    }

    public ForcedBiomeZone(int centerX, int centerZ, int size, Holder<Biome> biome, String description,
                           @javax.annotation.Nullable ZoneClimateTarget climateTarget) {
        this(centerX, centerZ, size, biome, description, climateTarget, TerrainShaping.NONE);
    }

    public ForcedBiomeZone(int centerX, int centerZ, int size, Holder<Biome> biome, String description,
                           @javax.annotation.Nullable ZoneClimateTarget climateTarget, TerrainShaping terrainShaping) {
        this(centerX, centerZ, size, biome, description, climateTarget, terrainShaping, -1);
    }

    /**
     * @param climateHaloWidth width of the climate-morph halo; ≤ 0 = the base
     *                         halo (zones persisted before it existed)
     */
    public ForcedBiomeZone(int centerX, int centerZ, int size, Holder<Biome> biome, String description,
                           @javax.annotation.Nullable ZoneClimateTarget climateTarget, TerrainShaping terrainShaping,
                           double climateHaloWidth) {
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.size = size;
        this.biome = biome;
        this.description = description;
        this.climateTarget = climateTarget;
        this.terrainShaping = terrainShaping;

        this.radius = size / 2.0;
        this.haloWidth = baseHalo(radius);
        this.climateHaloWidth = Math.min(MAX_CLIMATE_HALO_WIDTH, Math.max(haloWidth, climateHaloWidth));

        // Pre-compute squared radii for fast reject/accept without sqrt
        double maxR = radius * (1.0 + NOISE_AMPLITUDE);
        this.maxPossibleRadiusSq = maxR * maxR;
        double morphMaxR = maxR + this.climateHaloWidth;
        this.morphMaxRadiusSq = morphMaxR * morphMaxR;

        double minR = radius * (1.0 - NOISE_AMPLITUDE);
        this.minPossibleRadiusSq = minR * minR;

        this.noiseOffsetX = centerX * 7 + centerZ * 13;
        this.noiseOffsetZ = centerZ * 7 + centerX * 17;
    }

    public int centerX() { return centerX; }
    public int centerZ() { return centerZ; }
    public int size() { return size; }
    public Holder<Biome> biome() { return biome; }
    public String description() { return description; }
    @javax.annotation.Nullable
    public ZoneClimateTarget climateTarget() { return climateTarget; }
    public TerrainShaping terrainShaping() { return terrainShaping; }
    public double climateHaloWidth() { return climateHaloWidth; }

    private static double baseHalo(double radius) {
        return Math.min(MAX_HALO_WIDTH, Math.max(MIN_HALO_WIDTH, radius * HALO_FRACTION));
    }

    /**
     * Climate-halo width for a zone of this size: the base halo plus
     * CLIMATE_HALO_PER_UNIT per unit of the larger temperature/humidity gap
     * between the target and the natural climate at the zone. Base halo when
     * either side is unknown.
     */
    public static double climateHaloFor(int size, @javax.annotation.Nullable ZoneClimateTarget target,
                                        @javax.annotation.Nullable Climate.TargetPoint natural) {
        double base = baseHalo(size / 2.0);
        if (target == null || natural == null) return base;
        double dt = Math.abs(Climate.unquantizeCoord(target.temperature()) - Climate.unquantizeCoord(natural.temperature()));
        double dh = Math.abs(Climate.unquantizeCoord(target.humidity()) - Climate.unquantizeCoord(natural.humidity()));
        return Math.min(MAX_CLIMATE_HALO_WIDTH, base + CLIMATE_HALO_PER_UNIT * Math.max(dt, dh));
    }

    /**
     * Largest possible extent of the zone including noise distortion and the
     * climate morphing halo — used by planners for spacing constraints.
     */
    public double maxFootprint() {
        return radius * (1.0 + NOISE_AMPLITUDE) + climateHaloWidth;
    }

    /**
     * Upper bound of {@link #maxFootprint()} for a zone that does not exist
     * yet: its climate halo is not known before placement, so the widest one.
     */
    public static double maxFootprint(int size) {
        return maxFootprint(size, MAX_CLIMATE_HALO_WIDTH);
    }

    /** {@link #maxFootprint()} for a zone that does not exist yet, with a known climate halo. */
    public static double maxFootprint(int size, double climateHaloWidth) {
        return size / 2.0 * (1.0 + NOISE_AMPLITUDE)
                + Math.min(MAX_CLIMATE_HALO_WIDTH, Math.max(baseHalo(size / 2.0), climateHaloWidth));
    }

    /**
     * Climate halo of a zone of this size placed where the natural climate is
     * {@code natural}, morphing toward its nearest target point — what the
     * planners will build, so spacing checks can use the real footprint.
     */
    public static double climateHaloAt(int size, java.util.List<Climate.ParameterPoint> targetPoints,
                                       Climate.TargetPoint natural) {
        Climate.ParameterPoint nearest = ClimateMatcher.nearestParameterPoint(natural, targetPoints);
        return climateHaloFor(size, nearest == null ? null : ZoneClimateTarget.fromParameterPoint(nearest), natural);
    }

    /**
     * Checks if a block position falls within this zone.
     * Deterministic noised circular boundary — the visual blending at edges is
     * handled by the climate morphing halo (see morphFactor), not by dithering.
     */
    /**
     * Conservative test: false only when no block of the rectangle can be in
     * the zone or its climate-morph halo (nearest point beyond the morph radius).
     */
    public boolean mayAffectArea(int minX, int minZ, int maxX, int maxZ) {
        double dx = Math.max(0, Math.max(minX - centerX, centerX - maxX));
        double dz = Math.max(0, Math.max(minZ - centerZ, centerZ - maxZ));
        return dx * dx + dz * dz <= morphMaxRadiusSq;
    }

    public boolean contains(int blockX, int blockZ) {
        double dx = blockX - centerX;
        double dz = blockZ - centerZ;

        // Squared-distance reject/accept first — avoids sqrt in ~95% of calls
        double distSq = dx * dx + dz * dz;
        if (distSq > maxPossibleRadiusSq) return false;
        if (distSq < minPossibleRadiusSq) return true;

        double distance = Math.sqrt(distSq);
        double noiseValue = sampleNoise(blockX + noiseOffsetX, blockZ + noiseOffsetZ, radius);
        double effectiveRadius = radius + noiseValue * radius * NOISE_AMPLITUDE;

        return distance <= effectiveRadius;
    }

    /**
     * Strength of the climate morphing at a block position: 1 inside the zone,
     * fading smoothly to 0 across the halo band outside the noised boundary.
     * Always 0 when the zone has no climate target.
     */
    public double morphFactor(int blockX, int blockZ) {
        if (climateTarget == null) return 0;
        return edgeFactor(blockX, blockZ, climateHaloWidth);
    }

    /**
     * Pure edge geometry over the base halo: 1 inside the zone, smoothstep
     * fade to 0 across it. Used by terrain shaping (and the continentalness
     * part of climate morphing, which must follow the reshaped terrain).
     */
    public double edgeFactor(int blockX, int blockZ) {
        return edgeFactor(blockX, blockZ, haloWidth);
    }

    private double edgeFactor(int blockX, int blockZ, double haloWidth) {
        double dx = blockX - centerX;
        double dz = blockZ - centerZ;
        double distSq = dx * dx + dz * dz;

        if (distSq > morphMaxRadiusSq) return 0;
        if (distSq < minPossibleRadiusSq) return 1;

        double distance = Math.sqrt(distSq);
        double noiseValue = sampleNoise(blockX + noiseOffsetX, blockZ + noiseOffsetZ, radius);
        double effectiveRadius = radius + noiseValue * radius * NOISE_AMPLITUDE;

        if (distance <= effectiveRadius) return 1;
        if (distance >= effectiveRadius + haloWidth) return 0;

        double t = 1.0 - (distance - effectiveRadius) / haloWidth;
        return t * t * (3 - 2 * t); // smoothstep for a gradual climate blend
    }

    /**
     * Simple 2D value noise with smooth interpolation (2 octaves).
     * Returns a value between -1 and 1.
     * The scale adapts to zone radius so larger zones have larger noise features.
     * Also used by ZoneTerrainShaper to give reshaped terrain gentle hills.
     */
    public static double sampleNoise(int x, int z, double radius) {
        // Noise feature size scales with zone radius
        double scale = Math.max(24.0, radius * 0.25);
        double nx = x / scale;
        double nz = z / scale;

        int ix = (int) Math.floor(nx);
        int iz = (int) Math.floor(nz);
        double fx = nx - ix;
        double fz = nz - iz;
        fx = fx * fx * (3 - 2 * fx);
        fz = fz * fz * (3 - 2 * fz);

        double v00 = hashToDouble(ix, iz);
        double v10 = hashToDouble(ix + 1, iz);
        double v01 = hashToDouble(ix, iz + 1);
        double v11 = hashToDouble(ix + 1, iz + 1);
        double v0 = v00 + (v10 - v00) * fx;
        double v1 = v01 + (v11 - v01) * fx;
        double value = v0 + (v1 - v0) * fz; // 0..1

        // Second octave at half scale for more detail
        double scale2 = scale * 0.5;
        double nx2 = x / scale2;
        double nz2 = z / scale2;
        int ix2 = (int) Math.floor(nx2);
        int iz2 = (int) Math.floor(nz2);
        double fx2 = nx2 - ix2;
        double fz2 = nz2 - iz2;
        fx2 = fx2 * fx2 * (3 - 2 * fx2);
        fz2 = fz2 * fz2 * (3 - 2 * fz2);
        double w00 = hashToDouble(ix2 + 137, iz2 + 259);
        double w10 = hashToDouble(ix2 + 138, iz2 + 259);
        double w01 = hashToDouble(ix2 + 137, iz2 + 260);
        double w11 = hashToDouble(ix2 + 138, iz2 + 260);
        double w0 = w00 + (w10 - w00) * fx2;
        double w1 = w01 + (w11 - w01) * fx2;
        double value2 = w0 + (w1 - w0) * fz2;

        double combined = value * 0.7 + value2 * 0.3;
        return combined * 2.0 - 1.0; // map 0..1 to -1..1
    }

    /** Hash a 2D integer coordinate to a double in [0, 1). */
    private static double hashToDouble(int x, int z) {
        long h = x * 3129871L ^ (long) z * 116129781L;
        h = h * h * 42317861L + h * 11L;
        return ((h >> 16) & 0xFFFFL) / 65536.0;
    }

    @Override
    public String toString() {
        return "ForcedBiomeZone{" + description + " at (" + centerX + ", " + centerZ + "), size=" + size + "}";
    }
}
