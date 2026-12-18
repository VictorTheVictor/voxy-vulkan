package me.cortex.voxy.commonImpl.mixin.minecraft;

import me.cortex.voxy.commonImpl.IWorldGetIdentifier;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.commonImpl.WorldSeedHelper;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.WritableLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Level.class)
public class MixinWorld implements IWorldGetIdentifier {
    @Unique
    private WorldIdentifier identifier;
    @Unique
    private ResourceKey<Level> voxy$key;
    @Unique
    private Holder<DimensionType> voxy$dimension;
    @Unique
    private boolean voxy$identifierComputed;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void voxy$injectIdentifier(WritableLevelData properties,
                                       ResourceKey<Level> key,
                                       RegistryAccess registryManager,
                                       Holder<DimensionType> dimensionEntry,
                                       boolean isClient,
                                       int maxChainedNeighborUpdates,
                                       CallbackInfo ci) {
        //Since 26.4 the biome seed is no longer passed to the level, so the identifier is computed lazily
        // (the server level is not fully constructed at this point)
        this.voxy$key = key;
        this.voxy$dimension = dimensionEntry;
    }

    @Override
    public WorldIdentifier voxy$getIdentifier() {
        if (!this.voxy$identifierComputed) {
            this.voxy$identifierComputed = true;
            if (this.voxy$key != null) {
                long seed = WorldSeedHelper.getBiomeSeed((Level)(Object)this, this.voxy$key);
                this.identifier = new WorldIdentifier(this.voxy$key, seed, this.voxy$dimension == null?null:this.voxy$dimension.unwrapKey().orElse(null));
            }
        }
        return this.identifier;
    }
}
