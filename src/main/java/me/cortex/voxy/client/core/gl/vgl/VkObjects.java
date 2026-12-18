package me.cortex.voxy.client.core.gl.vgl;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.opengl.GL46C.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * The GL objects emulated by the vulkan backend
 */
final class VkObjects {
    private VkObjects() {}

    //All object types share one name space, GL allows overlapping names between types but sharing is simpler and never ambiguous
    private static int NEXT_NAME = 1;
    static synchronized int newName() {
        return NEXT_NAME++;
    }

    static final Int2ObjectOpenHashMap<Buf> BUFFERS = new Int2ObjectOpenHashMap<>();
    static final Int2ObjectOpenHashMap<Tex> TEXTURES = new Int2ObjectOpenHashMap<>();
    static final Int2ObjectOpenHashMap<Sampler> SAMPLERS = new Int2ObjectOpenHashMap<>();
    static final Int2ObjectOpenHashMap<Framebuffer> FRAMEBUFFERS = new Int2ObjectOpenHashMap<>();
    static final Int2ObjectOpenHashMap<ShaderObj> SHADERS = new Int2ObjectOpenHashMap<>();
    static final Int2ObjectOpenHashMap<Program> PROGRAMS = new Int2ObjectOpenHashMap<>();
    static final Int2ObjectOpenHashMap<Vao> VAOS = new Int2ObjectOpenHashMap<>();

    //==================== Buffers
    static final class Buf {
        final int name;
        VkCtx.BufferAlloc alloc;
        long size;
        int flags;

        Buf(int name) {
            this.name = name;
        }

        long vk() {
            if (this.alloc == null) throw new IllegalStateException("Buffer " + this.name + " has no storage");
            return this.alloc.buffer();
        }
    }

    static Buf buf(int name) {
        var b = BUFFERS.get(name);
        if (b == null) throw new IllegalArgumentException("Unknown buffer " + name);
        return b;
    }

    //==================== Textures
    static final class Tex {
        final int name;
        int glFormat;
        int vkFormat;
        int width, height, levels;
        int aspect;//Full aspect of the format
        long image;
        long allocation;
        boolean external;//Owned by minecraft
        Tex parent;//For texture views, the texture owning the image
        int baseLevelOffset;//Offset into the parent's levels for texture views
        int usage;

        //Sampling state stored on the texture object
        final SamplerState samplerState = new SamplerState();
        int baseLevel = 0;
        int maxLevel = 1000;
        boolean stencilMode = false;

        final Long2LongOpenHashMap views = new Long2LongOpenHashMap();

        Tex(int name) {
            this.name = name;
        }

        boolean allocated() {
            return this.image != 0;
        }

        int levelWidth(int lvl) {
            return Math.max(1, this.width >> lvl);
        }

        int levelHeight(int lvl) {
            return Math.max(1, this.height >> lvl);
        }

        /**
         * Gets (creating if needed) an image view of the given level range and aspect
         */
        long view(int baseLevel, int levelCount, int aspect, int format) {
            if (format == 0) format = this.vkFormat;
            long key = ((long) baseLevel) | ((long) levelCount << 8) | ((long) aspect << 16) | ((long) format << 24);
            long view = this.views.get(key);
            if (view != 0) return view;
            try (var stack = MemoryStack.stackPush()) {
                var ci = VkImageViewCreateInfo.calloc(stack).sType$Default()
                        .image(this.image)
                        .viewType(VK_IMAGE_VIEW_TYPE_2D)
                        .format(format);
                ci.subresourceRange()
                        .aspectMask(aspect)
                        .baseMipLevel(baseLevel + this.baseLevelOffset)
                        .levelCount(levelCount)
                        .baseArrayLayer(0)
                        .layerCount(1);
                LongBuffer p = stack.callocLong(1);
                VkCtx.check(vkCreateImageView(VkCtx.vk, ci, null, p), "vkCreateImageView");
                view = p.get(0);
            }
            this.views.put(key, view);
            return view;
        }

        int samplingAspect() {
            if ((this.aspect & VK_IMAGE_ASPECT_COLOR_BIT) != 0) return VK_IMAGE_ASPECT_COLOR_BIT;
            if (this.stencilMode && (this.aspect & VK_IMAGE_ASPECT_STENCIL_BIT) != 0) return VK_IMAGE_ASPECT_STENCIL_BIT;
            return VK_IMAGE_ASPECT_DEPTH_BIT;
        }

        /**
         * View used when sampling the texture, respecting the base and max level
         */
        long sampleView() {
            int base = Math.min(this.baseLevel, this.levels - 1);
            int max = Math.min(this.maxLevel, this.levels - 1);
            return this.view(base, Math.max(1, max - base + 1), this.samplingAspect(), 0);
        }

        long attachmentView(int level) {
            return this.view(level, 1, this.aspect, 0);
        }

        void destroy() {
            var views = this.views.values().toLongArray();
            this.views.clear();
            long image = this.image;
            long alloc = this.allocation;
            boolean owns = !this.external && this.parent == null;
            this.image = 0;
            VkCtx.destroyLater(() -> {
                for (long v : views) vkDestroyImageView(VkCtx.vk, v, null);
                if (owns && image != 0) Vma.vmaDestroyImage(VkCtx.vma, image, alloc);
            });
        }
    }

    static Tex tex(int name) {
        var t = TEXTURES.get(name);
        if (t == null) throw new IllegalArgumentException("Unknown texture " + name);
        return t;
    }

    record FormatInfo(int vkFormat, int aspect, int texelSize) {}

    static int depthStencilFallback(int vkFormat) {
        if (!formatSupports(vkFormat, VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT)) {
            if (vkFormat == VK_FORMAT_D24_UNORM_S8_UINT) return VK_FORMAT_D32_SFLOAT_S8_UINT;
            if (vkFormat == VK_FORMAT_X8_D24_UNORM_PACK32) return VK_FORMAT_D32_SFLOAT;
        }
        return vkFormat;
    }

    private static final Map<Integer, Integer> FORMAT_FEATURES = new HashMap<>();
    static boolean formatSupports(int vkFormat, int feature) {
        int features = FORMAT_FEATURES.computeIfAbsent(vkFormat, f -> {
            try (var stack = MemoryStack.stackPush()) {
                var props = VkFormatProperties.calloc(stack);
                vkGetPhysicalDeviceFormatProperties(VkCtx.vk.getPhysicalDevice(), f, props);
                return props.optimalTilingFeatures();
            }
        });
        return (features & feature) == feature;
    }

    static FormatInfo format(int glFormat) {
        int color = VK_IMAGE_ASPECT_COLOR_BIT;
        int depth = VK_IMAGE_ASPECT_DEPTH_BIT;
        int ds = VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT;
        return switch (glFormat) {
            case GL_RGBA8 -> new FormatInfo(VK_FORMAT_R8G8B8A8_UNORM, color, 4);
            case GL_SRGB8_ALPHA8 -> new FormatInfo(VK_FORMAT_R8G8B8A8_SRGB, color, 4);
            case GL_RGBA16F -> new FormatInfo(VK_FORMAT_R16G16B16A16_SFLOAT, color, 8);
            case GL_RGBA32F -> new FormatInfo(VK_FORMAT_R32G32B32A32_SFLOAT, color, 16);
            case GL_RGBA32UI -> new FormatInfo(VK_FORMAT_R32G32B32A32_UINT, color, 16);
            case GL_RG16F -> new FormatInfo(VK_FORMAT_R16G16_SFLOAT, color, 4);
            case GL_RG16 -> new FormatInfo(VK_FORMAT_R16G16_UNORM, color, 4);
            case GL_RG16UI -> new FormatInfo(VK_FORMAT_R16G16_UINT, color, 4);
            case GL_RG32UI -> new FormatInfo(VK_FORMAT_R32G32_UINT, color, 8);
            case GL_RG8 -> new FormatInfo(VK_FORMAT_R8G8_UNORM, color, 2);
            case GL_R8 -> new FormatInfo(VK_FORMAT_R8_UNORM, color, 1);
            case GL_R16F -> new FormatInfo(VK_FORMAT_R16_SFLOAT, color, 2);
            case GL_R32UI -> new FormatInfo(VK_FORMAT_R32_UINT, color, 4);
            case GL_R32I -> new FormatInfo(VK_FORMAT_R32_SINT, color, 4);
            case GL_R32F -> new FormatInfo(VK_FORMAT_R32_SFLOAT, color, 4);
            case GL_DEPTH_COMPONENT24 -> new FormatInfo(depthStencilFallback(VK_FORMAT_X8_D24_UNORM_PACK32), depth, 4);
            case GL_DEPTH_COMPONENT32F, GL_DEPTH_COMPONENT32 -> new FormatInfo(VK_FORMAT_D32_SFLOAT, depth, 4);
            case GL_DEPTH24_STENCIL8 -> {
                int f = depthStencilFallback(VK_FORMAT_D24_UNORM_S8_UINT);
                yield new FormatInfo(f, ds, f == VK_FORMAT_D24_UNORM_S8_UINT ? 4 : 8);
            }
            case GL_DEPTH32F_STENCIL8 -> new FormatInfo(VK_FORMAT_D32_SFLOAT_S8_UINT, ds, 8);
            default -> throw new IllegalArgumentException("Unsupported texture format 0x" + Integer.toHexString(glFormat));
        };
    }

    static void allocateImage(Tex tex, int glFormat, int levels, int width, int height) {
        var fmt = format(glFormat);
        tex.glFormat = glFormat;
        tex.vkFormat = fmt.vkFormat;
        tex.aspect = fmt.aspect;
        tex.width = width;
        tex.height = height;
        tex.levels = levels;

        int usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        if ((fmt.aspect & VK_IMAGE_ASPECT_COLOR_BIT) != 0) {
            if (formatSupports(fmt.vkFormat, VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT)) usage |= VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
            if (formatSupports(fmt.vkFormat, VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT)) usage |= VK_IMAGE_USAGE_STORAGE_BIT;
        } else {
            usage |= VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
        }
        tex.usage = usage;

        try (var stack = MemoryStack.stackPush()) {
            var ici = VkImageCreateInfo.calloc(stack).sType$Default()
                    .imageType(VK_IMAGE_TYPE_2D)
                    .format(fmt.vkFormat)
                    .mipLevels(levels)
                    .arrayLayers(1)
                    .samples(VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(usage)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            ici.extent().set(width, height, 1);
            var aci = VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
            LongBuffer pImage = stack.callocLong(1);
            PointerBuffer pAlloc = stack.callocPointer(1);
            VkCtx.check(Vma.vmaCreateImage(VkCtx.vma, ici, aci, pImage, pAlloc, null), "vmaCreateImage");
            tex.image = pImage.get(0);
            tex.allocation = pAlloc.get(0);

            //Transition to general layout, all voxy images live in the general layout
            var barrier = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                    .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                    .newLayout(VK_IMAGE_LAYOUT_GENERAL)
                    .srcAccessMask(0)
                    .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(tex.image);
            barrier.subresourceRange().aspectMask(fmt.aspect).baseMipLevel(0).levelCount(levels).baseArrayLayer(0).layerCount(1);
            vkCmdPipelineBarrier(VkCtx.initCmd(), VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, barrier);
        }
    }

    //==================== Samplers
    static final class SamplerState {
        int minFilter = GL_NEAREST_MIPMAP_LINEAR;
        int magFilter = GL_LINEAR;
        int wrapS = GL_REPEAT, wrapT = GL_REPEAT, wrapR = GL_REPEAT;
        int compareMode = GL_NONE;
        int compareFunc = GL_LEQUAL;
        float minLod = -1000, maxLod = 1000;

        SamplerState copy() {
            var s = new SamplerState();
            s.minFilter = this.minFilter;
            s.magFilter = this.magFilter;
            s.wrapS = this.wrapS;
            s.wrapT = this.wrapT;
            s.wrapR = this.wrapR;
            s.compareMode = this.compareMode;
            s.compareFunc = this.compareFunc;
            s.minLod = this.minLod;
            s.maxLod = this.maxLod;
            return s;
        }

        void set(int pname, float value) {
            switch (pname) {
                case GL_TEXTURE_MIN_FILTER -> this.minFilter = (int) value;
                case GL_TEXTURE_MAG_FILTER -> this.magFilter = (int) value;
                case GL_TEXTURE_WRAP_S -> this.wrapS = (int) value;
                case GL_TEXTURE_WRAP_T -> this.wrapT = (int) value;
                case GL_TEXTURE_WRAP_R -> this.wrapR = (int) value;
                case GL_TEXTURE_COMPARE_MODE -> this.compareMode = (int) value;
                case GL_TEXTURE_COMPARE_FUNC -> this.compareFunc = (int) value;
                case GL_TEXTURE_MIN_LOD -> this.minLod = value;
                case GL_TEXTURE_MAX_LOD -> this.maxLod = value;
                default -> {}
            }
        }

        private record Key(int minFilter, int magFilter, int wrapS, int wrapT, int wrapR, int compareMode, int compareFunc, float minLod, float maxLod) {}

        private static final Map<Key, Long> CACHE = new HashMap<>();

        long vk() {
            var key = new Key(this.minFilter, this.magFilter, this.wrapS, this.wrapT, this.wrapR, this.compareMode, this.compareFunc, this.minLod, this.maxLod);
            Long existing = CACHE.get(key);
            if (existing != null) return existing;
            try (var stack = MemoryStack.stackPush()) {
                boolean mip = this.minFilter == GL_NEAREST_MIPMAP_NEAREST || this.minFilter == GL_NEAREST_MIPMAP_LINEAR
                        || this.minFilter == GL_LINEAR_MIPMAP_NEAREST || this.minFilter == GL_LINEAR_MIPMAP_LINEAR;
                int minF = (this.minFilter == GL_LINEAR || this.minFilter == GL_LINEAR_MIPMAP_NEAREST || this.minFilter == GL_LINEAR_MIPMAP_LINEAR) ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
                int mipMode = (this.minFilter == GL_NEAREST_MIPMAP_LINEAR || this.minFilter == GL_LINEAR_MIPMAP_LINEAR) ? VK_SAMPLER_MIPMAP_MODE_LINEAR : VK_SAMPLER_MIPMAP_MODE_NEAREST;
                var ci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                        .magFilter(this.magFilter == GL_LINEAR ? VK_FILTER_LINEAR : VK_FILTER_NEAREST)
                        .minFilter(minF)
                        .mipmapMode(mipMode)
                        .addressModeU(wrap(this.wrapS))
                        .addressModeV(wrap(this.wrapT))
                        .addressModeW(wrap(this.wrapR))
                        .compareEnable(this.compareMode != GL_NONE)
                        .compareOp(VkState.compareOp(this.compareFunc))
                        .minLod(mip ? Math.max(0, this.minLod) : 0)
                        .maxLod(mip ? Math.max(0, Math.min(this.maxLod, 1000)) : 0.25f)
                        .borderColor(VK_BORDER_COLOR_FLOAT_TRANSPARENT_BLACK);
                LongBuffer p = stack.callocLong(1);
                VkCtx.check(vkCreateSampler(VkCtx.vk, ci, null, p), "vkCreateSampler");
                CACHE.put(key, p.get(0));
                return p.get(0);
            }
        }

        private static int wrap(int gl) {
            return switch (gl) {
                case GL_CLAMP_TO_EDGE -> VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
                case GL_CLAMP_TO_BORDER -> VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_BORDER;
                case GL_MIRRORED_REPEAT -> VK_SAMPLER_ADDRESS_MODE_MIRRORED_REPEAT;
                default -> VK_SAMPLER_ADDRESS_MODE_REPEAT;
            };
        }
    }

    static final class Sampler {
        final int name;
        final SamplerState state = new SamplerState();

        Sampler(int name) {
            this.name = name;
        }
    }

    //==================== Framebuffers
    static final class Framebuffer {
        final int name;
        final int[] colorTex = new int[8];
        final int[] colorLevel = new int[8];
        int depthTex, depthLevel;
        int stencilTex, stencilLevel;
        int[] drawBuffers = {GL_COLOR_ATTACHMENT0};
        int version;

        Framebuffer(int name) {
            this.name = name;
        }
    }

    //==================== Vertex arrays
    static final class Vao {
        final int name;
        int elementBuffer;

        Vao(int name) {
            this.name = name;
        }
    }

    //==================== Shaders and programs
    static final class ShaderObj {
        final int name;
        final int type;
        String source = "";
        VkShaders.StageSource translated;
        String log = "";
        boolean compiled;

        ShaderObj(int name, int type) {
            this.name = name;
            this.type = type;
        }
    }

    static final class Program {
        final int name;
        final List<ShaderObj> attached = new ArrayList<>();
        boolean linked;
        String log = "";

        boolean isCompute;
        final List<long[]> modules = new ArrayList<>();//{stageBit, module}
        int stageMask;
        VkShaders.Binding[] bindings = new VkShaders.Binding[0];
        long setLayout;
        long pipelineLayout;
        int pushSize;
        VkShaders.PushLayout pushLayout;
        final Map<String, Integer> uniformLocations = new HashMap<>();//Loose uniform name -> GL location
        final ByteBuffer pushData = org.lwjgl.system.MemoryUtil.memCalloc(256);
        long computePipeline;
        final Map<VkState.PipelineKey, Long> graphicsPipelines = new HashMap<>();

        Program(int name) {
            this.name = name;
        }

        void destroyVk() {
            var modules = new ArrayList<>(this.modules);
            long setLayout = this.setLayout;
            long pipelineLayout = this.pipelineLayout;
            long compute = this.computePipeline;
            var pipelines = new ArrayList<>(this.graphicsPipelines.values());
            this.modules.clear();
            this.graphicsPipelines.clear();
            this.setLayout = 0;
            this.pipelineLayout = 0;
            this.computePipeline = 0;
            VkCtx.destroyLater(() -> {
                for (long p : pipelines) vkDestroyPipeline(VkCtx.vk, p, null);
                if (compute != 0) vkDestroyPipeline(VkCtx.vk, compute, null);
                for (long[] m : modules) vkDestroyShaderModule(VkCtx.vk, m[1], null);
                if (pipelineLayout != 0) vkDestroyPipelineLayout(VkCtx.vk, pipelineLayout, null);
                if (setLayout != 0) vkDestroyDescriptorSetLayout(VkCtx.vk, setLayout, null);
            });
        }
    }
}
