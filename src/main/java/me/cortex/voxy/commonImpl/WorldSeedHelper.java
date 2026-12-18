package me.cortex.voxy.commonImpl;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeManager;

/**
 * Before 26.4 every level was given the obfuscated biome zoom seed (the server sent it to the client), and it
 * was part of the voxy world identifier. 26.4 removed it from levels and from the network protocol, so it is
 * recomputed here where possible (server levels and the integrated server), keeping existing singleplayer
 * storage identifiers stable. On remote servers the seed is unknown and 0 is used.
 */
public final class WorldSeedHelper {
    private WorldSeedHelper() {}

    public static long getBiomeSeed(Level level, ResourceKey<Level> key) {
        if (level instanceof ServerLevel sl) {
            return BiomeManager.obfuscateSeed(sl.getSeed());
        }
        if (FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT) {
            return Client.getBiomeSeed(key);
        }
        return 0;
    }

    private static final class Client {
        private static long getBiomeSeed(ResourceKey<Level> key) {
            var server = Minecraft.getInstance().getSingleplayerServer();
            if (server == null) {
                return 0;
            }
            var level = server.getLevel(key);
            if (level == null) {
                return 0;
            }
            return BiomeManager.obfuscateSeed(level.getSeed());
        }
    }
}
