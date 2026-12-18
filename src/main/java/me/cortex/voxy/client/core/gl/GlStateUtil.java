package me.cortex.voxy.client.core.gl;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.opengl.GlDevice;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;

/**
 * Since 26.4 the GL state manager is an instance owned by the {@link GlDevice} instead of a set of static methods.
 */
public final class GlStateUtil {
    private GlStateUtil() {}

    public static GlStateManager sm() {
        return ((GlDevice) ((FrontendGpuDevice) RenderSystem.getDevice()).backend).stateManager();
    }
}
