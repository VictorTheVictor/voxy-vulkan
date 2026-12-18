package me.cortex.voxy.client.core.gl.vgl;

/**
 * Emulation of the subset of OpenGL used by voxy on top of minecraft's Vulkan device.
 * Every entry point not overridden here falls through to {@link VkGLStubs} and throws.
 */
public final class VkGL extends VkGLStubs {
    private VkGL() {}

    static UnsupportedOperationException unsupported(String name) {
        return new UnsupportedOperationException("Voxy Vulkan backend does not implement " + name);
    }
}
