package me.cortex.voxy.client.mixin.minecraft.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import me.cortex.voxy.client.core.gl.vgl.VkCtx;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

//Safety net: if voxy suspended minecrafts render pass and something records into it before voxy resumed it, resume first
@Mixin(value = VulkanRenderPass.class, remap = false)
public class MixinVulkanRenderPass {
    @Inject(method = {"setPipeline", "pushConstants", "setViewport", "enableScissor", "disableScissor", "pushDescriptors", "nextSubpass"}, at = @At("HEAD"), require = 0)
    private void voxy$resumeIfSuspended(CallbackInfo ci) {
        VkCtx.resumeMcPass();
    }
}
