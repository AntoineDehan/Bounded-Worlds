package net.denlille.bounded_worlds.mixin;

import net.denlille.bounded_worlds.biome.ZoneBiomeResolver;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.BelowZeroRetrogen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hooks the last step that picks the resolver for a chunk's biome fill
 * (NoiseBasedChunkGenerator.doCreateBiomes, and Bye-Pregen's replacement of
 * it, both call it) to route affected chunks through ZoneBiomeResolver.
 */
@Mixin(BelowZeroRetrogen.class)
public abstract class BelowZeroRetrogenMixin {

    @Inject(method = "getBiomeResolver", at = @At("RETURN"), cancellable = true)
    private static void boundedWorlds$routeBiomeFill(BiomeResolver resolver, ChunkAccess chunk,
                                                     CallbackInfoReturnable<BiomeResolver> cir) {
        BiomeResolver current = cir.getReturnValue();
        BiomeResolver routed = ZoneBiomeResolver.wrapIfNeeded(current, chunk.getPos());
        if (routed != current) {
            cir.setReturnValue(routed);
        }
    }
}
