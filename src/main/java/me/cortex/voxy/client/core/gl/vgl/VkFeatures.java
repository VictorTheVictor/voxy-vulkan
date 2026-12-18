package me.cortex.voxy.client.core.gl.vgl;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import me.cortex.voxy.client.mixin.minecraft.vulkan.AccessorVulkanDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceIndexTypeUint8FeaturesEXT;

import java.util.Set;

/**
 * Vulkan device features voxy requires, these are injected into minecraft's optional feature sets so that
 * they are enabled at device creation if the device supports them
 */
public final class VkFeatures {
    private VkFeatures() {}

    private static final VulkanPNextStruct DYNAMIC_RENDERING_STRUCT = new VulkanPNextStruct(VkPhysicalDeviceDynamicRenderingFeaturesKHR.class);
    private static final VulkanPNextStruct INDEX_UINT8_STRUCT = new VulkanPNextStruct(VkPhysicalDeviceIndexTypeUint8FeaturesEXT.class);

    public static final FeatureSet VOXY_CORE = new FeatureSet(
            "Voxy core",
            Set.of("VK_KHR_dynamic_rendering", "VK_KHR_push_descriptor", "VK_EXT_index_type_uint8"),
            Set.of(
                    new VulkanFeature(DYNAMIC_RENDERING_STRUCT, "dynamicRendering"),
                    new VulkanFeature(INDEX_UINT8_STRUCT, "indexTypeUint8"),
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "drawIndirectCount"),
                    new VulkanFeature(VulkanFeatureSets.VK11_FEATURES_STRUCT, "shaderDrawParameters"),
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt64"),
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "fragmentStoresAndAtomics"),
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "vertexPipelineStoresAndAtomics"),
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "independentBlend")
            )
    );

    public static Set<FeatureSet> featureSets() {
        return Set.of(VOXY_CORE);
    }

    public static boolean hasCore(VulkanDevice device) {
        return ((AccessorVulkanDevice) device).voxy$enabledFeatures().contains(VOXY_CORE);
    }

    public static boolean hasWireframe(VulkanDevice device) {
        return ((AccessorVulkanDevice) device).voxy$enabledFeatures().contains(VulkanFeatureSets.WIREFRAME_FEATURESET);
    }
}
