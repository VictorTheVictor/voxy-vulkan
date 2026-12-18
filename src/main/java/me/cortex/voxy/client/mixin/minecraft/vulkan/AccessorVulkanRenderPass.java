package me.cortex.voxy.client.mixin.minecraft.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import com.mojang.renderpearl.api.commands.RenderPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = VulkanRenderPass.class, remap = false)
public interface AccessorVulkanRenderPass {
    @Accessor("pipeline")
    VulkanRenderPipeline voxy$pipeline();

    @Accessor("anyDescriptorDirty")
    void voxy$setAnyDescriptorDirty(boolean dirty);

    @Accessor("renderArea")
    RenderPass.RenderArea voxy$renderArea();

    @Accessor("outputWidth")
    int voxy$outputWidth();

    @Accessor("outputHeight")
    int voxy$outputHeight();
}
