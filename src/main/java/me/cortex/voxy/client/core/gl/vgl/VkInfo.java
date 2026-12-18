package me.cortex.voxy.client.core.gl.vgl;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import static org.lwjgl.vulkan.VK12.*;

/**
 * Device information used to fill voxy's capabilities when running on vulkan
 */
public final class VkInfo {
    public final int vendorId;
    public final int driverId;
    public final String deviceName;
    public final boolean subgroupArithmetic;
    public final long maxStorageBufferRange;
    public final int minStorageBufferOffsetAlignment;

    public VkInfo() {
        VkCtx.ensureInit();
        try (var stack = MemoryStack.stackPush()) {
            var driver = VkPhysicalDeviceDriverProperties.calloc(stack).sType$Default();
            var v11 = VkPhysicalDeviceVulkan11Properties.calloc(stack).sType$Default().pNext(driver.address());
            var props = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(v11.address());
            vkGetPhysicalDeviceProperties2(VkCtx.vk.getPhysicalDevice(), props);
            this.vendorId = props.properties().vendorID();
            this.driverId = driver.driverID();
            this.deviceName = props.properties().deviceNameString();
            int needed = VK11.VK_SUBGROUP_FEATURE_BASIC_BIT | VK11.VK_SUBGROUP_FEATURE_ARITHMETIC_BIT;
            //Voxy's subgroup prefix sum (util/prefixsum/inital3.comp) only works with 32 or 64 wide subgroups.
            // Other widths (lavapipe's 8, or Intel's varying 8/16/32 in compute) give a wrong sort of the
            // translucent draws, so those devices take the plain shared memory prefix sum instead.
            int subgroupSize = v11.subgroupSize();
            boolean fixedWidth = (subgroupSize == 32 && (this.vendorId == 0x10DE || this.vendorId == 0x1002)) || (subgroupSize == 64 && this.vendorId == 0x1002);
            this.subgroupArithmetic = (v11.subgroupSupportedOperations() & needed) == needed
                    && (v11.subgroupSupportedStages() & VK_SHADER_STAGE_COMPUTE_BIT) != 0
                    && fixedWidth;
            this.maxStorageBufferRange = Integer.toUnsignedLong(props.properties().limits().maxStorageBufferRange());
            this.minStorageBufferOffsetAlignment = (int) props.properties().limits().minStorageBufferOffsetAlignment();
        }
    }

    public boolean isNvidia() {
        return this.vendorId == 0x10DE;
    }

    public boolean isAmd() {
        return this.vendorId == 0x1002;
    }

    public boolean isIntel() {
        return this.vendorId == 0x8086;
    }

    public boolean isMesa() {
        return switch (this.driverId) {
            case VK12.VK_DRIVER_ID_MESA_RADV, VK12.VK_DRIVER_ID_INTEL_OPEN_SOURCE_MESA, VK12.VK_DRIVER_ID_MESA_LLVMPIPE,
                 VK13.VK_DRIVER_ID_MESA_TURNIP, VK13.VK_DRIVER_ID_MESA_V3DV, VK13.VK_DRIVER_ID_MESA_PANVK,
                 VK13.VK_DRIVER_ID_MESA_VENUS, VK13.VK_DRIVER_ID_MESA_DOZEN, VK13.VK_DRIVER_ID_MESA_NVK -> true;
            default -> false;
        };
    }
}
