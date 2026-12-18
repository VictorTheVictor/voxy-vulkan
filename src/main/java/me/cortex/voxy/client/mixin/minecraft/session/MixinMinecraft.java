package me.cortex.voxy.client.mixin.minecraft.session;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.api.device.GpuBackend;
import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import me.cortex.voxy.client.core.gl.vgl.VkFeatures;
import me.cortex.voxy.client.ClientSessionEvents;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public class MixinMinecraft {
    @WrapOperation(method = "<init>", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuBackend;createDevice(Ljava/lang/String;ILcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;"))
    private static GpuDevice voxy$checkDeviceSupport(GpuBackend instance, String applicationName, int applicationVersion, GpuDebugOptions gpuDebugOptions, Operation<GpuDevice> original) throws BackendCreationException {
        var device = original.call(instance, applicationName, applicationVersion, gpuDebugOptions);
        if (instance instanceof VulkanBackend && device instanceof FrontendGpuDevice fgd && fgd.backend instanceof VulkanDevice vkDevice) {
            if (!VkFeatures.hasCore(vkDevice)) {
                //Voxy needs device features that this vulkan device does not provide, fall back to the next backend (opengl)
                device.close();
                throw new BackendCreationException("Voxy requires vulkan device features (dynamic rendering, push descriptors, draw indirect count, int64, uint8 indices) not supported by this device", BackendCreationException.Reason.OTHER);
            }
        }
        return device;
    }


    @Inject(method = "disconnect(Lnet/minecraft/client/gui/screens/Screen;ZZ)V", at = @At("TAIL"))
    private void voxy$injectWorldClose(CallbackInfo ci) {
        if (ClientSessionEvents.inSession) {
            ClientSessionEvents.sessionEnd();
        }
    }
}
