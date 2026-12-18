package me.cortex.voxy.client.mixin.minecraft.vulkan;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import me.cortex.voxy.client.core.gl.vgl.VkCtx;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = VulkanCommandEncoder.class, remap = false)
public class MixinVulkanCommandEncoder {
    @Inject(method = "createRenderPass", at = @At("HEAD"))
    private void voxy$captureRenderPass(RenderPassDescriptor descriptor, CallbackInfoReturnable<?> cir) {
        VkCtx.onMcRenderPassBegin(descriptor);
    }

    //Minecraft is about to record outside a render pass: close any dynamic rendering voxy left open
    @Inject(method = "commandBuffer", at = @At("HEAD"))
    private void voxy$closeVoxyRendering(CallbackInfoReturnable<?> cir) {
        VkCtx.onMcCommandBuffer();
    }

    //If voxy suspended the active minecraft render pass, it must be resumed before minecraft ends it or submits
    @Inject(method = {"submitRenderPass", "submit"}, at = @At("HEAD"))
    private void voxy$resumeBeforeEnd(CallbackInfo ci) {
        VkCtx.resumeMcPass();
    }
}
