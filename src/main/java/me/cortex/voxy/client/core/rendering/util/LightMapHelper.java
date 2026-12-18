package me.cortex.voxy.client.core.rendering.util;


import static me.cortex.voxy.client.core.gl.vgl.VGL.*;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import net.minecraft.client.Minecraft;

public class LightMapHelper {
    private static final int LM_SAMPLER;
    static {
        LM_SAMPLER = glCreateSamplers();
        glSamplerParameteri(LM_SAMPLER, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glSamplerParameteri(LM_SAMPLER, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glSamplerParameteri(LM_SAMPLER, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glSamplerParameteri(LM_SAMPLER, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glSamplerParameteri(LM_SAMPLER, GL_TEXTURE_WRAP_R, GL_CLAMP_TO_EDGE);
    }

    public static void bind(int lightingIndex) {
        glBindSampler(lightingIndex, LM_SAMPLER);
        glBindTextureUnit(lightingIndex, getLightmapTextureId());
    }

    public static int getLightmapTextureId() {
        var texture = Minecraft.getInstance().gameRenderer.levelLightmap().texture();
        if (VK) {
            return me.cortex.voxy.client.core.gl.vgl.VkGL.externalTexture(texture);
        }
        return ((GlTexture) texture).glId();
    }
}