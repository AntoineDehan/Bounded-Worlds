package net.denlille.bounded_worlds.mixin;

import net.denlille.bounded_worlds.event.WorldBorderHandler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.progress.ChunkProgressListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Runs Bounded Worlds' setup (border, zones, ring) between level creation and
 * spawn-area generation, so the spawn chunks are generated with the zones.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {

    @Inject(method = "prepareLevels", at = @At("HEAD"))
    private void boundedWorlds$setupBeforeSpawnArea(ChunkProgressListener listener, CallbackInfo ci) {
        WorldBorderHandler.beforeSpawnPreparation((MinecraftServer) (Object) this);
    }
}
