package me.cortex.voxy.client.core.gl.vgl;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;

public final class VoxyGpuBackend {
    private VoxyGpuBackend() {}

    public static boolean isVulkan() {
        var device = RenderSystem.tryGetDevice();
        if (device == null) {
            throw new IllegalStateException("Voxy GPU backend queried before the minecraft gpu device was created");
        }
        return ((FrontendGpuDevice) device).backend instanceof VulkanDevice;
    }

    public static VulkanDevice vulkanDevice() {
        return (VulkanDevice) ((FrontendGpuDevice) RenderSystem.getDevice()).backend;
    }
}
