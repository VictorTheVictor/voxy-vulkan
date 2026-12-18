package me.cortex.voxy.client.mixin.minecraft.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = VulkanCommandEncoder.class, remap = false)
public interface AccessorVulkanCommandEncoder {
    @Accessor("currentCommandBuffer")
    VkCommandBuffer voxy$currentCommandBuffer();

    @Accessor("currentRenderPass")
    VulkanRenderPass voxy$currentRenderPass();

    @Accessor("currentSubmitIndex")
    long voxy$currentSubmitIndex();

    @Accessor("submitSemaphore")
    long voxy$submitSemaphore();

    @Invoker("commandBuffer")
    VkCommandBuffer voxy$commandBuffer();

    @Invoker("objectInitCommandBuffer")
    VkCommandBuffer voxy$objectInitCommandBuffer();
}
