package me.cortex.voxy.client.core.gl.vgl;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import me.cortex.voxy.client.core.gl.vgl.VkObjects.*;
import me.cortex.voxy.common.Logger;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.*;
import java.util.*;

import static me.cortex.voxy.client.core.gl.vgl.VkState.*;
import static me.cortex.voxy.client.core.gl.vgl.VkObjects.*;
import static org.lwjgl.opengl.GL46C.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Emulation of the subset of OpenGL used by voxy on top of minecraft's Vulkan device.
 * Every entry point not overridden here falls through to {@link VkGLStubs} and throws.
 */
public final class VkGL extends VkGLStubs {
    private VkGL() {}

    static UnsupportedOperationException unsupported(String name) {
        return new UnsupportedOperationException("Voxy Vulkan backend does not implement " + name);
    }

    //==================== External (minecraft owned) textures
    private static final Map<VulkanGpuTexture, Tex> EXTERNAL = new IdentityHashMap<>();

    /**
     * Registers a minecraft texture with the emulation layer and returns its emulated GL name
     */
    public static int externalTexture(GpuTextureView view) {
        return externalTexture(((VulkanGpuTextureView) view).texture());
    }

    public static int externalTexture(com.mojang.renderpearl.api.textures.GpuTexture gpuTexture) {
        VkCtx.ensureInit();
        var texture = (VulkanGpuTexture) gpuTexture;
        //Purge textures minecraft has since closed
        EXTERNAL.entrySet().removeIf(e -> {
            if (e.getKey().isClosed()) {
                e.getValue().destroy();
                TEXTURES.remove(e.getValue().name);
                return true;
            }
            return false;
        });
        var tex = EXTERNAL.get(texture);
        if (tex == null) {
            tex = new Tex(VkObjects.newName());
            tex.external = true;
            tex.image = texture.vkImage();
            tex.vkFormat = VulkanConst.toVk(texture.getFormat());
            tex.aspect = VulkanConst.formatAspectMask(texture.getFormat());
            tex.width = texture.getWidth(0);
            tex.height = texture.getHeight(0);
            tex.levels = texture.getMipLevels();
            tex.glFormat = switch (tex.vkFormat) {
                case VK_FORMAT_D32_SFLOAT -> GL_DEPTH_COMPONENT32F;
                case VK_FORMAT_D24_UNORM_S8_UINT -> GL_DEPTH24_STENCIL8;
                case VK_FORMAT_D32_SFLOAT_S8_UINT -> GL_DEPTH32F_STENCIL8;
                default -> GL_RGBA8;
            };
            EXTERNAL.put(texture, tex);
            TEXTURES.put(tex.name, tex);
        }
        return tex.name;
    }

    //==================== Objects: buffers
    public static int glCreateBuffers() {
        int name = VkObjects.newName();
        BUFFERS.put(name, new Buf(name));
        return name;
    }

    public static void glDeleteBuffers(int name) {
        var b = BUFFERS.remove(name);
        if (b != null && b.alloc != null) {
            VkCtx.destroyBufferLater(b.alloc);
            b.alloc = null;
        }
    }

    public static void nglNamedBufferStorage(int name, long size, long data, int flags) {
        var b = buf(name);
        if (b.alloc != null) throw new IllegalStateException("Buffer storage already allocated");
        if ((flags & 0x0400) != 0) {
            throw unsupported("sparse buffers");
        }
        int host = (flags & GL_MAP_READ_BIT) != 0 ? 2 : ((flags & GL_MAP_WRITE_BIT) != 0 ? 1 : 0);
        b.alloc = VkCtx.createBuffer(size, VkCtx.ALL_BUFFER_USAGE, host);
        b.size = size;
        b.flags = flags;
        if (data != 0) {
            if (b.alloc.mapped() != 0) {
                MemoryUtil.memCopy(data, b.alloc.mapped(), size);
            } else {
                uploadToBuffer(b, 0, data, size);
            }
        }
    }

    public static void glNamedBufferStorage(int name, long size, int flags) {
        nglNamedBufferStorage(name, size, 0, flags);
    }

    public static void glNamedBufferStorage(int name, ByteBuffer data, int flags) {
        nglNamedBufferStorage(name, data.remaining(), MemoryUtil.memAddress(data), flags);
    }

    private static void uploadToBuffer(Buf b, long offset, long data, long size) {
        var staging = VkCtx.staging(size);
        MemoryUtil.memCopy(data, staging.ptr(), size);
        var cb = VkCtx.outsideRendering();
        try (var stack = MemoryStack.stackPush()) {
            var region = VkBufferCopy.calloc(1, stack).srcOffset(staging.offset()).dstOffset(offset).size(size);
            vkCmdCopyBuffer(cb, staging.buffer(), b.vk(), region);
        }
        VkCtx.dirty = true;
    }

    public static long nglMapNamedBufferRange(int name, long offset, long length, int access) {
        var b = buf(name);
        if (b.alloc.mapped() == 0) throw new IllegalStateException("Buffer " + name + " is not host visible");
        return b.alloc.mapped() + offset;
    }

    public static long nglMapNamedBuffer(int name, int access) {
        return nglMapNamedBufferRange(name, 0, buf(name).size, access);
    }

    public static boolean glUnmapNamedBuffer(int name) {
        return true;
    }

    public static void glFlushMappedNamedBufferRange(int name, long offset, long length) {
        //All mapped memory is host coherent
    }

    private static int clearPatternSize(int internalFormat) {
        return switch (internalFormat) {
            case GL_R8UI, GL_R8, GL_R8I -> 1;
            case GL_R16UI, GL_R16, GL_RG8, GL_RG8UI -> 2;
            case GL_R32UI, GL_R32I, GL_R32F, GL_RGBA8, GL_RGBA8UI, GL_RG16UI, GL_RG16 -> 4;
            case GL_RG32UI, GL_RG32F, GL_RGBA16UI -> 8;
            case GL_RGBA32UI, GL_RGBA32F, GL_RGBA32I -> 16;
            default -> throw new IllegalArgumentException("Unsupported clear format 0x" + Integer.toHexString(internalFormat));
        };
    }

    private static void clearBuffer(Buf b, long offset, long size, int internalFormat, long data) {
        int psize = clearPatternSize(internalFormat);
        byte[] pattern = new byte[psize];
        if (data != 0) {
            for (int i = 0; i < psize; i++) pattern[i] = MemoryUtil.memGetByte(data + i);
        }
        boolean allSame = true;
        for (int i = 1; i < psize; i++) allSame &= pattern[i] == pattern[0];
        int fillValue;
        boolean canFill;
        if (psize == 4) {
            fillValue = (pattern[0] & 0xFF) | ((pattern[1] & 0xFF) << 8) | ((pattern[2] & 0xFF) << 16) | ((pattern[3] & 0xFF) << 24);
            canFill = true;
        } else if (allSame) {
            int v = pattern[0] & 0xFF;
            fillValue = v | (v << 8) | (v << 16) | (v << 24);
            canFill = true;
        } else if (psize % 4 == 0) {
            //Pattern of multiple of 4 bytes where all words are the same can still be filled
            int first = MemoryUtil.memGetInt(data);
            boolean same = true;
            for (int i = 4; i < psize; i += 4) same &= MemoryUtil.memGetInt(data + i) == first;
            fillValue = first;
            canFill = same;
        } else {
            fillValue = 0;
            canFill = false;
        }
        if (canFill && (offset & 3) == 0 && (size & 3) == 0) {
            var cb = VkCtx.outsideRendering();
            vkCmdFillBuffer(cb, b.vk(), offset, size, fillValue);
            VkCtx.dirty = true;
            return;
        }
        //Generic path, replicate the pattern into staging memory and copy
        long ptr = MemoryUtil.nmemAlloc(size);
        try {
            for (long i = 0; i < size; i += psize) {
                for (int j = 0; j < psize && i + j < size; j++) {
                    MemoryUtil.memPutByte(ptr + i + j, pattern[j]);
                }
            }
            uploadToBuffer(b, offset, ptr, size);
        } finally {
            MemoryUtil.nmemFree(ptr);
        }
    }

    public static void nglClearNamedBufferData(int name, int internalFormat, int format, int type, long data) {
        var b = buf(name);
        clearBuffer(b, 0, b.size & ~3L, internalFormat, data);
    }

    public static void nglClearNamedBufferSubData(int name, int internalFormat, long offset, long size, int format, int type, long data) {
        clearBuffer(buf(name), offset, size, internalFormat, data);
    }

    public static void glClearNamedBufferData(int name, int internalFormat, int format, int type, int[] data) {
        try (var stack = MemoryStack.stackPush()) {
            nglClearNamedBufferData(name, internalFormat, format, type, MemoryUtil.memAddress(stack.ints(data)));
        }
    }

    public static void glClearNamedBufferSubData(int name, int internalFormat, long offset, long size, int format, int type, int[] data) {
        try (var stack = MemoryStack.stackPush()) {
            nglClearNamedBufferSubData(name, internalFormat, offset, size, format, type, MemoryUtil.memAddress(stack.ints(data)));
        }
    }

    public static void glClearNamedBufferData(int name, int internalFormat, int format, int type, ByteBuffer data) {
        nglClearNamedBufferData(name, internalFormat, format, type, data == null ? 0 : MemoryUtil.memAddress(data));
    }

    public static void glClearNamedBufferData(int name, int internalFormat, int format, int type, IntBuffer data) {
        nglClearNamedBufferData(name, internalFormat, format, type, data == null ? 0 : MemoryUtil.memAddress(data));
    }

    public static void glClearNamedBufferSubData(int name, int internalFormat, long offset, long size, int format, int type, ByteBuffer data) {
        nglClearNamedBufferSubData(name, internalFormat, offset, size, format, type, data == null ? 0 : MemoryUtil.memAddress(data));
    }

    public static void glClearNamedBufferSubData(int name, int internalFormat, long offset, long size, int format, int type, IntBuffer data) {
        nglClearNamedBufferSubData(name, internalFormat, offset, size, format, type, data == null ? 0 : MemoryUtil.memAddress(data));
    }

    public static void glCopyNamedBufferSubData(int src, int dst, long srcOffset, long dstOffset, long size) {
        if (size == 0) return;
        var cb = VkCtx.outsideRendering();
        try (var stack = MemoryStack.stackPush()) {
            var region = VkBufferCopy.calloc(1, stack).srcOffset(srcOffset).dstOffset(dstOffset).size(size);
            vkCmdCopyBuffer(cb, buf(src).vk(), buf(dst).vk(), region);
        }
        VkCtx.dirty = true;
    }

    private static void readBuffer(int name, long offset, long dst, long size) {
        var b = buf(name);
        VkCtx.BufferAlloc readback = null;
        long src;
        if (b.alloc.mapped() != 0) {
            src = b.alloc.mapped() + offset;
        } else {
            readback = VkCtx.createBuffer(size, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 2);
            var cb = VkCtx.outsideRendering();
            try (var stack = MemoryStack.stackPush()) {
                vkCmdCopyBuffer(cb, b.vk(), readback.buffer(), VkBufferCopy.calloc(1, stack).srcOffset(offset).dstOffset(0).size(size));
            }
            VkCtx.dirty = true;
            src = readback.mapped();
        }
        VkCtx.barrier(VkCtx.outsideRendering());
        if (!VkCtx.finish()) {
            if (readback != null) VkCtx.destroyBufferLater(readback);
            throw new IllegalStateException("Cannot read back buffer data inside a render pass on vulkan");
        }
        MemoryUtil.memCopy(src, dst, size);
        if (readback != null) VkCtx.destroyBufferLater(readback);
    }

    public static void glGetNamedBufferSubData(int name, long offset, ByteBuffer data) {
        readBuffer(name, offset, MemoryUtil.memAddress(data), data.remaining());
    }

    public static void glGetNamedBufferSubData(int name, long offset, IntBuffer data) {
        readBuffer(name, offset, MemoryUtil.memAddress(data), data.remaining() * 4L);
    }

    public static void glGetNamedBufferSubData(int name, long offset, LongBuffer data) {
        readBuffer(name, offset, MemoryUtil.memAddress(data), data.remaining() * 8L);
    }

    public static void glGetNamedBufferSubData(int name, long offset, int[] data) {
        long tmp = MemoryUtil.nmemAlloc(data.length * 4L);
        try {
            readBuffer(name, offset, tmp, data.length * 4L);
            MemoryUtil.memIntBuffer(tmp, data.length).get(data);
        } finally {
            MemoryUtil.nmemFree(tmp);
        }
    }

    public static void glGetNamedBufferSubData(int name, long offset, long[] data) {
        long tmp = MemoryUtil.nmemAlloc(data.length * 8L);
        try {
            readBuffer(name, offset, tmp, data.length * 8L);
            MemoryUtil.memLongBuffer(tmp, data.length).get(data);
        } finally {
            MemoryUtil.nmemFree(tmp);
        }
    }

    //==================== Buffer bindings
    public static void glBindBuffer(int target, int name) {
        switch (target) {
            case GL_ELEMENT_ARRAY_BUFFER -> {
                if (VkState.vao != 0) VAOS.get(VkState.vao).elementBuffer = name;
                else noVaoElementBuffer = name;
            }
            case GL_DRAW_INDIRECT_BUFFER -> drawIndirectBuffer = name;
            case GL_DISPATCH_INDIRECT_BUFFER -> dispatchIndirectBuffer = name;
            case GL_PARAMETER_BUFFER -> parameterBuffer = name;
            case GL_PIXEL_PACK_BUFFER -> pixelPackBuffer = name;
            case GL_PIXEL_UNPACK_BUFFER -> pixelUnpackBuffer = name;
            case GL_UNIFORM_BUFFER -> genericUniformBuffer = name;
            case GL_SHADER_STORAGE_BUFFER -> genericStorageBuffer = name;
            case GL_ARRAY_BUFFER -> arrayBuffer = name;
            case GL_COPY_READ_BUFFER -> copyReadBuffer = name;
            case GL_COPY_WRITE_BUFFER -> copyWriteBuffer = name;
            default -> throw new IllegalArgumentException("Unsupported buffer target 0x" + Integer.toHexString(target));
        }
    }

    public static void glBindBufferRange(int target, int index, int name, long offset, long size) {
        if (target == GL_UNIFORM_BUFFER) {
            uboBuf[index] = name;
            uboOff[index] = offset;
            uboSize[index] = size;
            genericUniformBuffer = name;
        } else if (target == GL_SHADER_STORAGE_BUFFER) {
            ssboBuf[index] = name;
            ssboOff[index] = offset;
            ssboSize[index] = size;
            genericStorageBuffer = name;
        } else {
            throw new IllegalArgumentException("Unsupported indexed buffer target 0x" + Integer.toHexString(target));
        }
    }

    public static void glBindBufferBase(int target, int index, int name) {
        glBindBufferRange(target, index, name, 0, 0);
    }

    public static void glBindBuffersBase(int target, int first, int[] names) {
        for (int i = 0; i < names.length; i++) glBindBufferBase(target, first + i, names[i]);
    }

    public static void glBindBuffersBase(int target, int first, IntBuffer names) {
        for (int i = 0; i < names.remaining(); i++) glBindBufferBase(target, first + i, names.get(names.position() + i));
    }

    public static void glBindBuffersRange(int target, int first, int[] names, PointerBuffer offsets, PointerBuffer sizes) {
        for (int i = 0; i < names.length; i++) glBindBufferRange(target, first + i, names[i], offsets.get(offsets.position() + i), sizes.get(sizes.position() + i));
    }

    public static void glBindBuffersRange(int target, int first, IntBuffer names, PointerBuffer offsets, PointerBuffer sizes) {
        for (int i = 0; i < names.remaining(); i++) glBindBufferRange(target, first + i, names.get(names.position() + i), offsets.get(offsets.position() + i), sizes.get(sizes.position() + i));
    }

    //==================== Textures
    public static int glCreateTextures(int target) {
        if (target != GL_TEXTURE_2D) throw unsupported("texture target 0x" + Integer.toHexString(target));
        return glGenTextures();
    }

    public static int glGenTextures() {
        int name = VkObjects.newName();
        TEXTURES.put(name, new Tex(name));
        return name;
    }

    public static void glDeleteTextures(int name) {
        var t = TEXTURES.remove(name);
        if (t != null) {
            if (t.external) {
                EXTERNAL.values().remove(t);
            }
            t.destroy();
        }
        for (int i = 0; i < MAX_TEX; i++) if (texUnit[i] == name) texUnit[i] = 0;
    }

    public static void glTextureStorage2D(int name, int levels, int internalFormat, int width, int height) {
        var t = tex(name);
        if (t.allocated()) throw new IllegalStateException("Texture already allocated");
        VkObjects.allocateImage(t, internalFormat, levels, width, height);
    }

    public static void glTextureView(int name, int target, int orig, int internalFormat, int minLevel, int numLevels, int minLayer, int numLayers) {
        var t = tex(name);
        var o = tex(orig);
        var root = o.parent != null ? o.parent : o;
        t.parent = root;
        t.image = o.image;
        t.allocation = 0;
        t.glFormat = internalFormat;
        t.vkFormat = VkObjects.format(internalFormat).vkFormat();
        t.aspect = o.aspect;
        t.width = o.levelWidth(minLevel);
        t.height = o.levelHeight(minLevel);
        t.levels = numLevels;
        t.baseLevelOffset = o.baseLevelOffset + minLevel;
        t.usage = o.usage;
    }

    public static void glTextureParameteri(int name, int pname, int value) {
        glTextureParameterf(name, pname, value);
    }

    public static void glTextureParameterf(int name, int pname, float value) {
        var t = tex(name);
        switch (pname) {
            case GL_TEXTURE_BASE_LEVEL -> t.baseLevel = (int) value;
            case GL_TEXTURE_MAX_LEVEL -> t.maxLevel = (int) value;
            case GL_DEPTH_STENCIL_TEXTURE_MODE -> t.stencilMode = ((int) value) == GL_STENCIL_INDEX;
            default -> t.samplerState.set(pname, value);
        }
    }

    public static int glGetTextureLevelParameteri(int name, int level, int pname) {
        var t = tex(name);
        return switch (pname) {
            case GL_TEXTURE_WIDTH -> t.levelWidth(level);
            case GL_TEXTURE_HEIGHT -> t.levelHeight(level);
            case GL_TEXTURE_INTERNAL_FORMAT -> t.glFormat;
            default -> throw unsupported("glGetTextureLevelParameteri 0x" + Integer.toHexString(pname));
        };
    }

    private static int pixelSize(int format, int type) {
        int components = switch (format) {
            case GL_RED, GL_RED_INTEGER, GL_DEPTH_COMPONENT, GL_STENCIL_INDEX -> 1;
            case GL_RG, GL_RG_INTEGER, GL_DEPTH_STENCIL -> 2;
            case GL_RGB, GL_BGR, GL_RGB_INTEGER -> 3;
            default -> 4;
        };
        return switch (type) {
            case GL_UNSIGNED_BYTE, GL_BYTE -> components;
            case GL_UNSIGNED_SHORT, GL_SHORT, GL_HALF_FLOAT -> components * 2;
            case GL_UNSIGNED_INT_8_8_8_8, GL_UNSIGNED_INT_8_8_8_8_REV, GL_UNSIGNED_INT_24_8, GL_UNSIGNED_INT_2_10_10_10_REV -> 4;
            case GL_FLOAT_32_UNSIGNED_INT_24_8_REV -> 8;
            default -> components * 4;
        };
    }

    public static void nglTextureSubImage2D(int name, int level, int x, int y, int width, int height, int format, int type, long pixels) {
        if (pixelUnpackBuffer != 0) throw unsupported("texture upload from pixel unpack buffer");
        var t = tex(name);
        if (format == GL_BGRA) throw unsupported("BGRA texture upload");
        int psize = pixelSize(format, type);
        int rowLength = unpackRowLength == 0 ? width : unpackRowLength;
        long rowStride = (long) rowLength * psize;
        if (unpackAlignment > 1) rowStride = (rowStride + unpackAlignment - 1) / unpackAlignment * unpackAlignment;
        long tight = (long) width * psize;
        var staging = VkCtx.staging(tight * height);
        long src = pixels + unpackSkipRows * rowStride + (long) unpackSkipPixels * psize;
        if (rowStride == tight) {
            MemoryUtil.memCopy(src, staging.ptr(), tight * height);
        } else {
            for (int row = 0; row < height; row++) {
                MemoryUtil.memCopy(src + row * rowStride, staging.ptr() + row * tight, tight);
            }
        }
        var cb = VkCtx.outsideRendering();
        try (var stack = MemoryStack.stackPush()) {
            var region = VkBufferImageCopy.calloc(1, stack)
                    .bufferOffset(staging.offset())
                    .bufferRowLength(width)
                    .bufferImageHeight(height);
            region.imageSubresource().aspectMask(t.samplingAspect()).mipLevel(level + t.baseLevelOffset).baseArrayLayer(0).layerCount(1);
            region.imageOffset().set(x, y, 0);
            region.imageExtent().set(width, height, 1);
            vkCmdCopyBufferToImage(cb, staging.buffer(), t.image, VK_IMAGE_LAYOUT_GENERAL, region);
        }
        VkCtx.dirty = true;
    }

    public static void nglClearTexImage(int name, int level, int format, int type, long data) {
        var t = tex(name);
        clearImage(t, level, format, type, data);
    }

    private static void clearImage(Tex t, int level, int format, int type, long data) {
        var cb = VkCtx.outsideRendering();
        try (var stack = MemoryStack.stackPush()) {
            var range = VkImageSubresourceRange.calloc(stack)
                    .baseMipLevel(level + t.baseLevelOffset).levelCount(1).baseArrayLayer(0).layerCount(1);
            if ((t.aspect & VK_IMAGE_ASPECT_COLOR_BIT) != 0) {
                range.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                var color = VkClearColorValue.calloc(stack);
                if (data != 0) {
                    //Only raw 32bit patterns are supported, interpret according to type
                    if (type == GL_FLOAT) {
                        int comps = pixelSize(format, type) / 4;
                        for (int i = 0; i < comps; i++) color.float32(i, MemoryUtil.memGetFloat(data + i * 4L));
                    } else if (type == GL_UNSIGNED_BYTE) {
                        int comps = pixelSize(format, type);
                        for (int i = 0; i < comps; i++) color.float32(i, (MemoryUtil.memGetByte(data + i) & 0xFF) / 255f);
                    } else {
                        int comps = pixelSize(format, type) / 4;
                        for (int i = 0; i < comps; i++) color.uint32(i, MemoryUtil.memGetInt(data + i * 4L));
                    }
                }
                vkCmdClearColorImage(cb, t.image, VK_IMAGE_LAYOUT_GENERAL, color, range);
            } else {
                range.aspectMask(t.aspect);
                var ds = VkClearDepthStencilValue.calloc(stack);
                if (data != 0 && type == GL_FLOAT) ds.depth(MemoryUtil.memGetFloat(data));
                vkCmdClearDepthStencilImage(cb, t.image, VK_IMAGE_LAYOUT_GENERAL, ds, range);
            }
        }
        VkCtx.dirty = true;
    }

    public static void glGetTextureImage(int name, int level, int format, int type, int[] pixels) {
        var t = tex(name);
        if (pixelPackBuffer != 0) throw unsupported("texture readback into pixel pack buffer");
        int w = t.levelWidth(level), h = t.levelHeight(level);
        long size = (long) w * h * pixelSize(format, type);
        var readback = VkCtx.createBuffer(size, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 2);
        var cb = VkCtx.outsideRendering();
        try (var stack = MemoryStack.stackPush()) {
            var region = VkBufferImageCopy.calloc(1, stack).bufferOffset(0).bufferRowLength(w).bufferImageHeight(h);
            region.imageSubresource().aspectMask(t.samplingAspect()).mipLevel(level + t.baseLevelOffset).baseArrayLayer(0).layerCount(1);
            region.imageExtent().set(w, h, 1);
            vkCmdCopyImageToBuffer(cb, t.image, VK_IMAGE_LAYOUT_GENERAL, readback.buffer(), region);
        }
        VkCtx.barrier(cb);
        if (!VkCtx.finish()) {
            VkCtx.destroyBufferLater(readback);
            throw new IllegalStateException("Cannot read back texture inside a render pass on vulkan");
        }
        MemoryUtil.memIntBuffer(readback.mapped(), (int) Math.min(pixels.length, size / 4)).get(pixels, 0, (int) Math.min(pixels.length, size / 4));
        VkCtx.destroyBufferLater(readback);
    }

    public static void glBindTextureUnit(int unit, int name) {
        texUnit[unit] = name;
    }

    public static void glBindTextures(int first, int[] names) {
        for (int i = 0; i < names.length; i++) texUnit[first + i] = names[i];
    }

    public static void glBindTextures(int first, IntBuffer names) {
        for (int i = 0; i < names.remaining(); i++) texUnit[first + i] = names.get(names.position() + i);
    }

    public static void glBindImageTexture(int unit, int name, int level, boolean layered, int layer, int access, int format) {
        imgTex[unit] = name;
        imgLevel[unit] = level;
        imgFormat[unit] = format;
    }

    public static void glPixelStorei(int pname, int value) {
        switch (pname) {
            case GL_UNPACK_ROW_LENGTH -> unpackRowLength = value;
            case GL_UNPACK_SKIP_ROWS -> unpackSkipRows = value;
            case GL_UNPACK_SKIP_PIXELS -> unpackSkipPixels = value;
            case GL_UNPACK_ALIGNMENT -> unpackAlignment = value;
            case GL_PACK_ROW_LENGTH -> packRowLength = value;
            case GL_PACK_SKIP_ROWS -> packSkipRows = value;
            case GL_PACK_SKIP_PIXELS -> packSkipPixels = value;
            case GL_PACK_ALIGNMENT -> packAlignment = value;
            default -> {}
        }
    }

    //==================== Renderbuffers (emulated as textures)
    public static int glCreateRenderbuffers() {
        return glGenTextures();
    }

    public static void glNamedRenderbufferStorage(int name, int internalFormat, int width, int height) {
        VkObjects.allocateImage(tex(name), internalFormat, 1, width, height);
    }

    public static void glDeleteRenderbuffers(int name) {
        glDeleteTextures(name);
    }

    //==================== Samplers
    public static int glGenSamplers() {
        int name = VkObjects.newName();
        SAMPLERS.put(name, new Sampler(name));
        return name;
    }

    public static int glCreateSamplers() {
        return glGenSamplers();
    }

    public static void glDeleteSamplers(int name) {
        SAMPLERS.remove(name);
        for (int i = 0; i < MAX_TEX; i++) if (samplerUnit[i] == name) samplerUnit[i] = 0;
    }

    public static void glSamplerParameteri(int name, int pname, int value) {
        SAMPLERS.get(name).state.set(pname, value);
    }

    public static void glBindSampler(int unit, int name) {
        samplerUnit[unit] = name;
    }

    public static void glBindSamplers(int first, int[] names) {
        for (int i = 0; i < names.length; i++) samplerUnit[first + i] = names[i];
    }

    public static void glBindSamplers(int first, IntBuffer names) {
        for (int i = 0; i < names.remaining(); i++) samplerUnit[first + i] = names.get(names.position() + i);
    }

    //==================== Framebuffers
    public static int glCreateFramebuffers() {
        int name = VkObjects.newName();
        FRAMEBUFFERS.put(name, new Framebuffer(name));
        return name;
    }

    public static void glDeleteFramebuffers(int name) {
        FRAMEBUFFERS.remove(name);
        if (drawFramebuffer == name) drawFramebuffer = 0;
        if (VkCtx.activeRendering != null && VkCtx.activeRendering.fb == name) VkCtx.endRendering();
    }

    public static void glNamedFramebufferTexture(int name, int attachment, int texture, int level) {
        var fb = FRAMEBUFFERS.get(name);
        switch (attachment) {
            case GL_DEPTH_ATTACHMENT -> {
                fb.depthTex = texture;
                fb.depthLevel = level;
            }
            case GL_STENCIL_ATTACHMENT -> {
                fb.stencilTex = texture;
                fb.stencilLevel = level;
            }
            case GL_DEPTH_STENCIL_ATTACHMENT -> {
                fb.depthTex = fb.stencilTex = texture;
                fb.depthLevel = fb.stencilLevel = level;
            }
            default -> {
                int idx = attachment - GL_COLOR_ATTACHMENT0;
                fb.colorTex[idx] = texture;
                fb.colorLevel[idx] = level;
            }
        }
        fb.version++;
    }

    public static void glNamedFramebufferRenderbuffer(int name, int attachment, int target, int renderbuffer) {
        glNamedFramebufferTexture(name, attachment, renderbuffer, 0);
    }

    public static void glNamedFramebufferDrawBuffers(int name, int[] buffers) {
        var fb = FRAMEBUFFERS.get(name);
        fb.drawBuffers = buffers.clone();
        fb.version++;
    }

    public static void glNamedFramebufferDrawBuffers(int name, IntBuffer buffers) {
        int[] arr = new int[buffers.remaining()];
        buffers.duplicate().get(arr);
        glNamedFramebufferDrawBuffers(name, arr);
    }

    public static void glNamedFramebufferDrawBuffers(int name, int buffer) {
        glNamedFramebufferDrawBuffers(name, new int[]{buffer});
    }

    public static void glNamedFramebufferDrawBuffer(int name, int buffer) {
        glNamedFramebufferDrawBuffers(name, buffer == GL_NONE ? new int[0] : new int[]{buffer});
    }

    public static int glCheckNamedFramebufferStatus(int name, int target) {
        return GL_FRAMEBUFFER_COMPLETE;
    }

    public static void glBindFramebuffer(int target, int name) {
        if (target == GL_FRAMEBUFFER || target == GL_DRAW_FRAMEBUFFER) drawFramebuffer = name;
        if (target == GL_FRAMEBUFFER || target == GL_READ_FRAMEBUFFER) readFramebuffer = name;
    }

    private static Tex attachmentFor(Framebuffer fb, int buffer, int drawbuffer) {
        return switch (buffer) {
            case GL_DEPTH, GL_DEPTH_STENCIL -> fb.depthTex == 0 ? null : tex(fb.depthTex);
            case GL_STENCIL -> fb.stencilTex == 0 ? null : tex(fb.stencilTex);
            default -> {
                int db = fb.drawBuffers[drawbuffer];
                yield db == GL_NONE ? null : tex(fb.colorTex[db - GL_COLOR_ATTACHMENT0]);
            }
        };
    }

    private static void clearDepthStencil(Framebuffer fb, int buffer, float depth, int stencil) {
        var t = attachmentFor(fb, buffer, 0);
        if (t == null) return;
        int aspect = switch (buffer) {
            case GL_DEPTH -> VK_IMAGE_ASPECT_DEPTH_BIT;
            case GL_STENCIL -> VK_IMAGE_ASPECT_STENCIL_BIT;
            default -> t.aspect;
        } & t.aspect;
        if (aspect == 0) return;
        int level = buffer == GL_STENCIL ? fb.stencilLevel : fb.depthLevel;
        var cb = VkCtx.outsideRendering();
        try (var stack = MemoryStack.stackPush()) {
            var range = VkImageSubresourceRange.calloc(stack).aspectMask(aspect)
                    .baseMipLevel(level + t.baseLevelOffset).levelCount(1).baseArrayLayer(0).layerCount(1);
            vkCmdClearDepthStencilImage(cb, t.image, VK_IMAGE_LAYOUT_GENERAL, VkClearDepthStencilValue.calloc(stack).depth(depth).stencil(stencil), range);
        }
        VkCtx.dirty = true;
    }

    public static void glClearNamedFramebufferfi(int name, int buffer, int drawbuffer, float depth, int stencil) {
        clearDepthStencil(FRAMEBUFFERS.get(name), buffer, depth, stencil);
    }

    public static void nglClearNamedFramebufferfv(int name, int buffer, int drawbuffer, long value) {
        var fb = FRAMEBUFFERS.get(name);
        if (buffer == GL_DEPTH) {
            clearDepthStencil(fb, GL_DEPTH, MemoryUtil.memGetFloat(value), 0);
            return;
        }
        var t = attachmentFor(fb, buffer, drawbuffer);
        if (t == null) return;
        int lvl = fb.colorLevel[fb.drawBuffers[drawbuffer] - GL_COLOR_ATTACHMENT0];
        clearImage(t, lvl, GL_RGBA, GL_FLOAT, value);
    }

    public static void nglClearNamedFramebufferiv(int name, int buffer, int drawbuffer, long value) {
        var fb = FRAMEBUFFERS.get(name);
        if (buffer == GL_STENCIL) {
            clearDepthStencil(fb, GL_STENCIL, 0, MemoryUtil.memGetInt(value));
            return;
        }
        var t = attachmentFor(fb, buffer, drawbuffer);
        if (t == null) return;
        int lvl = fb.colorLevel[fb.drawBuffers[drawbuffer] - GL_COLOR_ATTACHMENT0];
        clearImage(t, lvl, GL_RGBA_INTEGER, GL_INT, value);
    }

    //==================== Vertex arrays
    public static int glCreateVertexArrays() {
        int name = VkObjects.newName();
        VAOS.put(name, new Vao(name));
        return name;
    }

    public static int glGenVertexArrays() {
        return glCreateVertexArrays();
    }

    public static void glDeleteVertexArrays(int name) {
        VAOS.remove(name);
        if (VkState.vao == name) VkState.vao = 0;
    }

    public static void glBindVertexArray(int name) {
        VkState.vao = name;
    }

    public static void glVertexArrayElementBuffer(int vao, int buffer) {
        VAOS.get(vao).elementBuffer = buffer;
    }

    //==================== Shaders and programs
    public static int glCreateShader(int type) {
        int name = VkObjects.newName();
        SHADERS.put(name, new ShaderObj(name, type));
        return name;
    }

    public static void nglShaderSource(int shader, int count, long strings, long lengths) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            long str = MemoryUtil.memGetAddress(strings + (long) i * org.lwjgl.system.Pointer.POINTER_SIZE);
            int len = lengths == 0 ? -1 : MemoryUtil.memGetInt(lengths + i * 4L);
            sb.append(len < 0 ? MemoryUtil.memUTF8(str) : MemoryUtil.memUTF8(str, len));
        }
        SHADERS.get(shader).source = sb.toString();
    }

    public static void glShaderSource(int shader, CharSequence source) {
        SHADERS.get(shader).source = source.toString();
    }

    public static void glShaderSource(int shader, CharSequence... sources) {
        SHADERS.get(shader).source = String.join("", sources);
    }

    public static void glCompileShader(int shader) {
        var s = SHADERS.get(shader);
        try {
            s.translated = VkShaders.translateStage(s.type, s.source, "voxy_shader_" + shader);
            s.compiled = true;
            s.log = "";
        } catch (VkShaders.CompileException e) {
            s.compiled = false;
            s.log = e.getMessage();
        }
    }

    public static int glGetShaderi(int shader, int pname) {
        var s = SHADERS.get(shader);
        return switch (pname) {
            case GL_COMPILE_STATUS -> s.compiled ? GL_TRUE : GL_FALSE;
            case GL_INFO_LOG_LENGTH -> s.log.length();
            case GL_SHADER_TYPE -> s.type;
            default -> throw unsupported("glGetShaderi 0x" + Integer.toHexString(pname));
        };
    }

    public static String glGetShaderInfoLog(int shader) {
        return SHADERS.get(shader).log;
    }

    public static String glGetShaderInfoLog(int shader, int maxLength) {
        return glGetShaderInfoLog(shader);
    }

    public static void glDeleteShader(int shader) {
        SHADERS.remove(shader);
    }

    public static int glCreateProgram() {
        int name = VkObjects.newName();
        PROGRAMS.put(name, new Program(name));
        return name;
    }

    public static void glAttachShader(int program, int shader) {
        PROGRAMS.get(program).attached.add(SHADERS.get(shader));
    }

    public static void glDetachShader(int program, int shader) {
        PROGRAMS.get(program).attached.removeIf(s -> s.name == shader);
    }

    public static void glLinkProgram(int name) {
        var program = PROGRAMS.get(name);
        program.destroyVk();
        program.linked = false;
        try {
            List<VkShaders.StageSource> stages = new ArrayList<>();
            for (var s : program.attached) {
                if (!s.compiled) throw new VkShaders.CompileException("Attached shader " + s.name + " was not compiled");
                var copy = new VkShaders.StageSource(s.type, s.translated.source);
                copy.pushUniforms.addAll(s.translated.pushUniforms);
                stages.add(copy);
            }
            VkShaders.assignVaryingLocations(stages);
            if (VkDebug.ENABLED) {
                for (var st : stages) VkDebug.dumpSource("program" + name + "_" + Integer.toHexString(st.glType) + ".glsl", st.source);
            }
            VkState.limits();
            var pushLayout = VkShaders.pushLayout(stages, VkState.maxPushConstants);
            program.uniformLocations.clear();
            for (var st : stages) for (var u : st.pushUniforms) program.uniformLocations.put(u.name(), u.location());
            for (var stage : stages) {
                stage.source = stage.source.replace(VkShaders.PUSH_PLACEHOLDER, pushLayout.block());
            }

            Map<Integer, Integer> bindingTypes = new TreeMap<>();
            if (pushLayout.size() > program.pushData.capacity()) {
                throw new VkShaders.CompileException("Loose uniforms too large: " + pushLayout.size());
            }
            int pushSize = pushLayout.ubo() ? 0 : pushLayout.size();
            int stageMask = 0;
            boolean compute = false;
            try (var stack = MemoryStack.stackPush()) {
                for (var stage : stages) {
                    var spirv = VkShaders.compile(stage.glType, stage.source, "voxy_program_" + name);
                    for (var b : VkShaders.reflect(spirv)) {
                        Integer prev = bindingTypes.put(b.binding(), b.descriptorType());
                        if (prev != null && prev != b.descriptorType()) {
                            throw new VkShaders.CompileException("Conflicting descriptor types at binding " + b.binding() + ": " + prev + " vs " + b.descriptorType() + " in stage 0x" + Integer.toHexString(stage.glType));
                        }
                    }
                    int stageBit = VkShaders.vkStage(stage.glType);
                    stageMask |= stageBit;
                    compute |= stage.glType == GL_COMPUTE_SHADER;
                    var mci = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv);
                    LongBuffer pModule = stack.callocLong(1);
                    VkCtx.check(vkCreateShaderModule(VkCtx.vk, mci, null, pModule), "vkCreateShaderModule");
                    program.modules.add(new long[]{stageBit, pModule.get(0)});
                }

                program.bindings = bindingTypes.entrySet().stream().map(e -> new VkShaders.Binding(e.getKey(), e.getValue())).toArray(VkShaders.Binding[]::new);
                program.stageMask = stageMask;
                program.pushSize = (pushSize + 3) & ~3;
                program.pushLayout = pushLayout;
                program.isCompute = compute;

                var layoutBindings = VkDescriptorSetLayoutBinding.calloc(program.bindings.length, stack);
                for (int i = 0; i < program.bindings.length; i++) {
                    layoutBindings.get(i)
                            .binding(program.bindings[i].binding())
                            .descriptorType(program.bindings[i].descriptorType())
                            .descriptorCount(1)
                            .stageFlags(stageMask);
                }
                var slci = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                        .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                        .pBindings(layoutBindings);
                LongBuffer p = stack.callocLong(1);
                VkCtx.check(vkCreateDescriptorSetLayout(VkCtx.vk, slci, null, p), "vkCreateDescriptorSetLayout");
                program.setLayout = p.get(0);

                var plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(program.setLayout));
                if (program.pushSize > 0) {
                    plci.pPushConstantRanges(VkPushConstantRange.calloc(1, stack).stageFlags(stageMask).offset(0).size(program.pushSize));
                }
                VkCtx.check(vkCreatePipelineLayout(VkCtx.vk, plci, null, p), "vkCreatePipelineLayout");
                program.pipelineLayout = p.get(0);

                if (compute) {
                    var cci = VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().layout(program.pipelineLayout);
                    cci.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(program.modules.getFirst()[1]).pName(stack.UTF8("main"));
                    VkCtx.check(vkCreateComputePipelines(VkCtx.vk, 0, cci, null, p), "vkCreateComputePipelines");
                    program.computePipeline = p.get(0);
                }
            }
            program.linked = true;
            program.log = "";
        } catch (VkShaders.CompileException e) {
            program.log = e.getMessage();
            Logger.error("Voxy vulkan shader compilation failed: " + e.getMessage());
            if (VK_DUMP_FAILED) {
                for (var s : program.attached) {
                    Logger.error("Stage source:\n" + (s.translated == null ? s.source : s.translated.source));
                }
            }
        }
    }

    private static final boolean VK_DUMP_FAILED = Boolean.getBoolean("voxy.vulkan.dumpShaders");

    public static int glGetProgrami(int program, int pname) {
        var p = PROGRAMS.get(program);
        return switch (pname) {
            case GL_LINK_STATUS -> p.linked ? GL_TRUE : GL_FALSE;
            case GL_INFO_LOG_LENGTH -> p.log.length();
            default -> throw unsupported("glGetProgrami 0x" + Integer.toHexString(pname));
        };
    }

    public static String glGetProgramInfoLog(int program) {
        return PROGRAMS.get(program).log;
    }

    public static String glGetProgramInfoLog(int program, int maxLength) {
        return glGetProgramInfoLog(program);
    }

    public static void glDeleteProgram(int name) {
        var p = PROGRAMS.remove(name);
        if (p != null) {
            p.destroyVk();
            MemoryUtil.memFree(p.pushData);
        }
        if (VkState.program == name) VkState.program = 0;
    }

    public static void glUseProgram(int name) {
        VkState.program = name;
    }

    //==================== Uniforms (push constants)
    private static ByteBuffer pushData(int location) {
        var p = PROGRAMS.get(VkState.program);
        if (p == null) throw new IllegalStateException("No program bound when setting uniform");
        return p.pushData;
    }

    //Offset of the uniform at the location in the bound program's push constants, or -1 if it is unused
    private static int pushOffset(int location) {
        if (location < 0) return -1;
        var p = PROGRAMS.get(VkState.program);
        if (p == null) throw new IllegalStateException("No program bound when setting uniform");
        return p.pushLayout == null ? -1 : p.pushLayout.offset(location);
    }

    public static void glUniform1i(int location, int v) {
        int o = pushOffset(location);
        if (o < 0) return;
        pushData(location).putInt(o, v);
    }

    public static void glUniform1ui(int location, int v) {
        glUniform1i(location, v);
    }

    public static void glUniform1f(int location, float v) {
        int o = pushOffset(location);
        if (o < 0) return;
        pushData(location).putFloat(o, v);
    }

    public static void glUniform2f(int location, float a, float b) {
        int o = pushOffset(location);
        if (o < 0) return;
        var d = pushData(location);
        d.putFloat(o, a).putFloat(o + 4, b);
    }

    public static void glUniform4f(int location, float a, float b, float c, float e) {
        int o = pushOffset(location);
        if (o < 0) return;
        var d = pushData(location);
        d.putFloat(o, a).putFloat(o + 4, b).putFloat(o + 8, c).putFloat(o + 12, e);
    }

    public static void nglUniformMatrix4fv(int location, int count, boolean transpose, long value) {
        int o = pushOffset(location);
        if (o < 0) return;
        if (transpose) throw unsupported("transposed matrix uniforms");
        if (count != 1) throw unsupported("matrix array uniforms");
        var d = pushData(location);
        MemoryUtil.memCopy(value, MemoryUtil.memAddress(d) + o, 64L);
    }

    //==================== Fixed function state
    public static void glEnable(int cap) {
        setCap(cap, true);
    }

    public static void glDisable(int cap) {
        setCap(cap, false);
    }

    public static void glEnablei(int cap, int index) {
        setCap(cap, true);
    }

    public static void glDisablei(int cap, int index) {
        setCap(cap, false);
    }

    private static void setCap(int cap, boolean value) {
        switch (cap) {
            case GL_DEPTH_TEST -> depthTest = value;
            case GL_STENCIL_TEST -> stencilTest = value;
            case GL_BLEND -> blend = value;
            case GL_CULL_FACE -> cullFace = value;
            default -> {}
        }
    }

    public static void glDepthFunc(int func) {
        depthFunc = func;
    }

    public static void glDepthMask(boolean flag) {
        depthMask = flag;
    }

    public static void glColorMask(boolean r, boolean g, boolean b, boolean a) {
        colorMask = (r ? 1 : 0) | (g ? 2 : 0) | (b ? 4 : 0) | (a ? 8 : 0);
    }

    public static void glStencilFunc(int func, int ref, int mask) {
        stencilFunc = func;
        stencilRef = ref;
        stencilValueMask = mask;
    }

    public static void glStencilOp(int sfail, int dpfail, int dppass) {
        stencilFail = sfail;
        stencilDepthFail = dpfail;
        stencilPass = dppass;
    }

    public static void glStencilMask(int mask) {
        stencilWriteMask = mask;
    }

    public static void glBlendFunc(int src, int dst) {
        glBlendFuncSeparate(src, dst, src, dst);
    }

    public static void glBlendFuncSeparate(int srcRGB, int dstRGB, int srcA, int dstA) {
        blendSrcRGB = srcRGB;
        blendDstRGB = dstRGB;
        blendSrcA = srcA;
        blendDstA = dstA;
    }

    public static void glBlendFuncSeparateiARB(int buf, int srcRGB, int dstRGB, int srcA, int dstA) {
        glBlendFuncSeparate(srcRGB, dstRGB, srcA, dstA);
    }

    public static void glBlendEquation(int mode) {
        blendEqRGB = blendEqA = mode;
    }

    public static void glFrontFace(int mode) {
        frontFace = mode;
    }

    public static void glPolygonMode(int face, int mode) {
        polygonMode = mode;
    }

    public static void glProvokingVertex(int mode) {
        //Vulkan always uses the first vertex convention
    }

    public static void glViewport(int x, int y, int w, int h) {
        viewport[0] = x;
        viewport[1] = y;
        viewport[2] = w;
        viewport[3] = h;
    }

    //==================== Draws and dispatches
    private static Program boundProgram() {
        var p = PROGRAMS.get(VkState.program);
        if (p == null || !p.linked) throw new IllegalStateException("No valid program bound");
        return p;
    }

    private static VkCommandBuffer prepareDraw(int mode) {
        var program = boundProgram();
        if (VkDebug.ENABLED) VkDebug.count("draw p" + program.name + " fb" + VkState.drawFramebuffer);
        var cb = VkCtx.cmd();
        var target = ensureRendering(cb);
        var key = currentKey(mode, target);
        if (VkDebug.dumping()) {
            VkDebug.note("draw p" + program.name + " vp=" + java.util.Arrays.toString(viewport) + " target=" + target.width + "x" + target.height + " key=" + key);
        }
        long pipeline = graphicsPipeline(program, key);
        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
        try (var stack = MemoryStack.stackPush()) {
            var vp = VkViewport.calloc(1, stack)
                    .x(viewport[0]).y(viewport[1])
                    .width(Math.max(1, viewport[2])).height(Math.max(1, viewport[3]))
                    .minDepth(0).maxDepth(1);
            vkCmdSetViewport(cb, 0, vp);
            var scissor = VkRect2D.calloc(1, stack);
            scissor.extent().set(target.width, target.height);
            vkCmdSetScissor(cb, 0, scissor);
        }
        bindResources(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, program);
        return cb;
    }

    private static void bindIndexBuffer(VkCommandBuffer cb, int type) {
        int name = elementBuffer();
        vkCmdBindIndexBuffer(cb, buf(name).vk(), 0, indexType(type));
    }

    public static void glDrawArrays(int mode, int first, int count) {
        var cb = prepareDraw(mode);
        vkCmdDraw(cb, count, 1, first, 0);
    }

    public static void glDrawElements(int mode, int count, int type, long indices) {
        glDrawElementsInstancedBaseInstance(mode, count, type, indices, 1, 0);
    }

    public static void glDrawElementsInstanced(int mode, int count, int type, long indices, int instances) {
        glDrawElementsInstancedBaseInstance(mode, count, type, indices, instances, 0);
    }

    public static void glDrawElementsInstancedBaseInstance(int mode, int count, int type, long indices, int instances, int baseInstance) {
        if (count == 0 || instances == 0) return;
        var cb = prepareDraw(mode);
        bindIndexBuffer(cb, type);
        vkCmdDrawIndexed(cb, count, instances, (int) (indices / indexSize(type)), 0, baseInstance);
    }

    public static void glDrawElementsIndirect(int mode, int type, long indirect) {
        if (VkDebug.dumping()) {
            VkDebug.peek("drawElementsIndirect p" + VkState.program + " cmd@" + indirect, buf(drawIndirectBuffer).vk(), indirect, 20);
        }
        var cb = prepareDraw(mode);
        bindIndexBuffer(cb, type);
        //Plain indirect draws were observed to be silently dropped (lavapipe) while indirect count draws work,
        // so single indirect draws go through the count path with a constant count of 1
        vkCmdDrawIndexedIndirectCount(cb, buf(drawIndirectBuffer).vk(), indirect, VkState.constantOneBuffer(), 0, 1, 20);

    }

    public static void glMultiDrawElementsIndirectCountARB(int mode, int type, long indirect, long drawcount, int maxdrawcount, int stride) {
        if (maxdrawcount == 0) return;
        if (VkDebug.dumping()) {
            VkDebug.peek("mdic p" + VkState.program + " count@" + drawcount, buf(parameterBuffer).vk(), drawcount, 4);
            VkDebug.peek("mdic p" + VkState.program + " cmds@" + indirect, buf(drawIndirectBuffer).vk(), indirect, 20 * 4);
        }
        var cb = prepareDraw(mode);
        bindIndexBuffer(cb, type);
        vkCmdDrawIndexedIndirectCount(cb, buf(drawIndirectBuffer).vk(), indirect, buf(parameterBuffer).vk(), drawcount, maxdrawcount, stride == 0 ? 20 : stride);
    }

    private static VkCommandBuffer prepareDispatch() {
        var program = boundProgram();
        if (!program.isCompute) throw new IllegalStateException("Bound program is not a compute program");
        if (VkDebug.ENABLED) VkDebug.count("dispatch p" + program.name);
        var cb = VkCtx.outsideRendering();
        vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, program.computePipeline);
        bindResources(cb, VK_PIPELINE_BIND_POINT_COMPUTE, program);
        return cb;
    }

    public static void glDispatchCompute(int x, int y, int z) {
        if (x == 0 || y == 0 || z == 0) return;
        var cb = prepareDispatch();
        vkCmdDispatch(cb, x, y, z);
        VkCtx.dirty = true;
    }

    public static void glDispatchComputeIndirect(long indirect) {
        if (VkDebug.dumping()) {
            VkDebug.peek("dci p" + VkState.program + " @" + indirect, buf(dispatchIndirectBuffer).vk(), indirect, 12);
        }
        var cb = prepareDispatch();
        vkCmdDispatchIndirect(cb, buf(dispatchIndirectBuffer).vk(), indirect);
        VkCtx.dirty = true;
    }

    //==================== Synchronization
    public static void glMemoryBarrier(int barriers) {
        VkCtx.endRendering();
        VkCtx.dirty = true;
    }

    public static void glTextureBarrier() {
        glMemoryBarrier(0);
    }

    public static void glFlush() {
    }

    public static void glFinish() {
        VkCtx.finish();
    }

    private static final Long2LongOpenHashMap FENCES = new Long2LongOpenHashMap();
    private static long NEXT_FENCE = 1;

    public static long glFenceSync(int condition, int flags) {
        long id = NEXT_FENCE++;
        FENCES.put(id, VkCtx.currentSubmitIndex());
        return id;
    }

    public static void glDeleteSync(long sync) {
        FENCES.remove(sync);
    }

    public static void nglGetSynciv(long sync, int pname, int count, long length, long values) {
        if (pname != GL_SYNC_STATUS) throw unsupported("glGetSynciv 0x" + Integer.toHexString(pname));
        boolean signaled = VkCtx.completedSubmitIndex() >= FENCES.get(sync);
        MemoryUtil.memPutInt(values, signaled ? GL_SIGNALED : GL_UNSIGNALED);
        if (length != 0) MemoryUtil.memPutInt(length, 1);
    }

    public static int glClientWaitSync(long sync, int flags, long timeout) {
        long idx = FENCES.get(sync);
        if (VkCtx.completedSubmitIndex() >= idx) return GL_ALREADY_SIGNALED;
        if (timeout == 0) return GL_TIMEOUT_EXPIRED;
        return VkCtx.waitSubmit(idx, timeout) ? GL_CONDITION_SATISFIED : GL_TIMEOUT_EXPIRED;
    }

    //==================== Queries (timestamps are not supported, report zero)
    public static int glGenQueries() {
        return VkObjects.newName();
    }

    public static void glDeleteQueries(int id) {
    }

    public static void glQueryCounter(int id, int target) {
    }

    public static int glGetQueryObjecti(int id, int pname) {
        return pname == GL_QUERY_RESULT_AVAILABLE ? GL_TRUE : 0;
    }

    public static long glGetQueryObjecti64(int id, int pname) {
        return 0;
    }

    //==================== Uniforms by program (direct state access) and lookups
    private static int programOffset(Program p, int location) {
        if (p == null || location < 0 || p.pushLayout == null) return -1;
        return p.pushLayout.offset(location);
    }

    public static int glGetUniformLocation(int program, CharSequence name) {
        var p = PROGRAMS.get(program);
        if (p == null) return -1;
        Integer loc = p.uniformLocations.get(name.toString());
        return loc == null ? -1 : loc;
    }

    public static void glProgramUniform1i(int program, int location, int v) {
        var p = PROGRAMS.get(program);
        int o = programOffset(p, location);
        if (o >= 0) p.pushData.putInt(o, v);
    }

    public static void glProgramUniform1f(int program, int location, float v) {
        var p = PROGRAMS.get(program);
        int o = programOffset(p, location);
        if (o >= 0) p.pushData.putFloat(o, v);
    }

    public static void glProgramUniform2f(int program, int location, float a, float b) {
        var p = PROGRAMS.get(program);
        int o = programOffset(p, location);
        if (o >= 0) p.pushData.putFloat(o, a).putFloat(o + 4, b);
    }

    public static void glProgramUniform3f(int program, int location, float a, float b, float c) {
        var p = PROGRAMS.get(program);
        int o = programOffset(p, location);
        if (o >= 0) p.pushData.putFloat(o, a).putFloat(o + 4, b).putFloat(o + 8, c);
    }

    public static void glUniform3f(int location, float a, float b, float c) {
        glProgramUniform3f(VkState.program, location, a, b, c);
    }

    //==================== Bind-to-edit textures (only GL_TEXTURE_2D)
    private static int activeTextureUnit;

    public static void glActiveTexture(int texture) {
        activeTextureUnit = texture - GL_TEXTURE0;
    }

    public static void glBindTexture(int target, int name) {
        if (target != GL_TEXTURE_2D) throw unsupported("texture target 0x" + Integer.toHexString(target));
        texUnit[activeTextureUnit] = name;
    }

    public static boolean glIsEnabled(int cap) {
        return switch (cap) {
            case GL_DEPTH_TEST -> depthTest;
            case GL_STENCIL_TEST -> stencilTest;
            case GL_BLEND -> blend;
            case GL_CULL_FACE -> cullFace;
            default -> false;
        };
    }

    public static void glGetBooleanv(int pname, ByteBuffer data) {
        if (pname != GL_COLOR_WRITEMASK) throw unsupported("glGetBooleanv 0x" + Integer.toHexString(pname));
        for (int i = 0; i < 4; i++) data.put(data.position() + i, (byte) ((colorMask >> i) & 1));
    }

    //==================== Mipmap generation and framebuffer blits
    public static void glGenerateTextureMipmap(int name) {
        var t = tex(name);
        if (t.levels <= 1) return;
        var cb = VkCtx.outsideRendering();
        try (var stack = MemoryStack.stackPush()) {
            var blit = VkImageBlit.calloc(1, stack);
            for (int level = 1; level < t.levels; level++) {
                var b = blit.get(0);
                b.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(t.baseLevelOffset + level - 1).baseArrayLayer(0).layerCount(1);
                b.srcOffsets(0).set(0, 0, 0);
                b.srcOffsets(1).set(t.levelWidth(level - 1), t.levelHeight(level - 1), 1);
                b.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(t.baseLevelOffset + level).baseArrayLayer(0).layerCount(1);
                b.dstOffsets(0).set(0, 0, 0);
                b.dstOffsets(1).set(t.levelWidth(level), t.levelHeight(level), 1);
                vkCmdBlitImage(cb, t.image, VK_IMAGE_LAYOUT_GENERAL, t.image, VK_IMAGE_LAYOUT_GENERAL, blit, VK_FILTER_LINEAR);
                VkCtx.barrier(cb);
            }
        }
        VkCtx.dirty = true;
    }

    /**
     * Only same sized, same format copies are supported (no scaling or format conversion), which covers copying
     * depth/stencil between framebuffers of matching size
     */
    public static void glBlitNamedFramebuffer(int read, int draw, int sx0, int sy0, int sx1, int sy1, int dx0, int dy0, int dx1, int dy1, int mask, int filter) {
        var src = FRAMEBUFFERS.get(read);
        var dst = FRAMEBUFFERS.get(draw);
        if (src == null || dst == null) throw unsupported("blits from or to the default framebuffer");
        if (sx1 - sx0 != dx1 - dx0 || sy1 - sy0 != dy1 - dy0) throw unsupported("scaled framebuffer blits");
        var cb = VkCtx.outsideRendering();
        try (var stack = MemoryStack.stackPush()) {
            var region = VkImageCopy.calloc(1, stack);
            if ((mask & GL_COLOR_BUFFER_BIT) != 0) {
                copyAttachment(cb, region, tex(src.colorTex[0]), src.colorLevel[0], tex(dst.colorTex[dst.drawBuffers[0] - GL_COLOR_ATTACHMENT0]), dst.colorLevel[dst.drawBuffers[0] - GL_COLOR_ATTACHMENT0], VK_IMAGE_ASPECT_COLOR_BIT, sx0, sy0, dx0, dy0, sx1 - sx0, sy1 - sy0);
            }
            int ds = ((mask & GL_DEPTH_BUFFER_BIT) != 0 ? VK_IMAGE_ASPECT_DEPTH_BIT : 0) | ((mask & GL_STENCIL_BUFFER_BIT) != 0 ? VK_IMAGE_ASPECT_STENCIL_BIT : 0);
            if (ds != 0) {
                int srcName = (ds & VK_IMAGE_ASPECT_DEPTH_BIT) != 0 ? src.depthTex : src.stencilTex;
                int dstName = (ds & VK_IMAGE_ASPECT_DEPTH_BIT) != 0 ? dst.depthTex : dst.stencilTex;
                if (srcName != 0 && dstName != 0) {
                    copyAttachment(cb, region, tex(srcName), src.depthLevel, tex(dstName), dst.depthLevel, ds, sx0, sy0, dx0, dy0, sx1 - sx0, sy1 - sy0);
                }
            }
        }
        VkCtx.dirty = true;
    }

    private static void copyAttachment(VkCommandBuffer cb, VkImageCopy.Buffer region, Tex s, int sLevel, Tex d, int dLevel, int aspect, int sx, int sy, int dx, int dy, int w, int h) {
        if (s.vkFormat != d.vkFormat) throw unsupported("framebuffer blits between different formats");
        aspect &= s.aspect & d.aspect;
        if (aspect == 0) return;
        var r = region.get(0);
        r.srcSubresource().aspectMask(aspect).mipLevel(s.baseLevelOffset + sLevel).baseArrayLayer(0).layerCount(1);
        r.srcOffset().set(sx, sy, 0);
        r.dstSubresource().aspectMask(aspect).mipLevel(d.baseLevelOffset + dLevel).baseArrayLayer(0).layerCount(1);
        r.dstOffset().set(dx, dy, 0);
        r.extent().set(w, h, 1);
        vkCmdCopyImage(cb, s.image, VK_IMAGE_LAYOUT_GENERAL, d.image, VK_IMAGE_LAYOUT_GENERAL, region);
    }

    //==================== Queries of state
    public static int glGetError() {
        return GL_NO_ERROR;
    }

    private static VkPhysicalDeviceLimits limits;

    private static VkPhysicalDeviceLimits limits() {
        if (limits == null) {
            VkCtx.ensureInit();
            var props = VkPhysicalDeviceProperties.calloc();
            vkGetPhysicalDeviceProperties(VkCtx.vk.getPhysicalDevice(), props);
            limits = props.limits();
        }
        return limits;
    }

    public static int glGetInteger(int pname) {
        return switch (pname) {
            case GL_DRAW_FRAMEBUFFER_BINDING -> drawFramebuffer;
            case GL_READ_FRAMEBUFFER_BINDING -> readFramebuffer;
            case GL_CURRENT_PROGRAM -> VkState.program;
            case GL_VERTEX_ARRAY_BINDING -> VkState.vao;
            case GL_ACTIVE_TEXTURE -> GL_TEXTURE0 + activeTextureUnit;
            case GL_TEXTURE_BINDING_2D -> texUnit[activeTextureUnit];
            case GL_SAMPLER_BINDING -> samplerUnit[activeTextureUnit];
            case GL_PIXEL_UNPACK_BUFFER_BINDING -> pixelUnpackBuffer;
            case GL_UNPACK_ROW_LENGTH -> unpackRowLength;
            case GL_UNPACK_SKIP_ROWS -> unpackSkipRows;
            case GL_UNPACK_SKIP_PIXELS -> unpackSkipPixels;
            case GL_UNPACK_ALIGNMENT -> unpackAlignment;
            case GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT -> (int) limits().minStorageBufferOffsetAlignment();
            case GL_UNIFORM_BUFFER_OFFSET_ALIGNMENT -> (int) limits().minUniformBufferOffsetAlignment();
            case GL_MAX_SHADER_STORAGE_BLOCK_SIZE -> (int) Math.min(Integer.MAX_VALUE, Integer.toUnsignedLong(limits().maxStorageBufferRange()));
            case GL_MAX_COMPUTE_WORK_GROUP_INVOCATIONS -> limits().maxComputeWorkGroupInvocations();
            default -> throw unsupported("glGetInteger 0x" + Integer.toHexString(pname));
        };
    }

    public static long glGetInteger64(int pname) {
        return switch (pname) {
            case GL_MAX_SHADER_STORAGE_BLOCK_SIZE -> Integer.toUnsignedLong(limits().maxStorageBufferRange());
            case GL_TIMESTAMP -> 0;
            default -> glGetInteger(pname);
        };
    }

    public static int glGetIntegeri(int pname, int index) {
        return switch (pname) {
            case GL_SHADER_STORAGE_BUFFER_BINDING -> ssboBuf[index];
            case GL_UNIFORM_BUFFER_BINDING -> uboBuf[index];
            default -> throw unsupported("glGetIntegeri 0x" + Integer.toHexString(pname));
        };
    }

    public static void glGetIntegerv(int pname, int[] data) {
        if (pname == GL_VIEWPORT) {
            System.arraycopy(viewport, 0, data, 0, 4);
        } else {
            data[0] = glGetInteger(pname);
        }
    }

    public static void glGetIntegerv(int pname, IntBuffer data) {
        if (pname == GL_VIEWPORT) {
            for (int i = 0; i < 4; i++) data.put(data.position() + i, viewport[i]);
        } else {
            data.put(data.position(), glGetInteger(pname));
        }
    }

    public static String glGetString(int name) {
        VkCtx.ensureInit();
        return switch (name) {
            case GL_VENDOR -> "Vulkan";
            case GL_RENDERER -> VkCtx.device.getDeviceInfo().toString();
            case GL_VERSION -> "4.6 (voxy vulkan emulation)";
            default -> "";
        };
    }

    //==================== Debug (no-ops)
    public static void glObjectLabel(int identifier, int name, CharSequence label) {
    }

    public static void glObjectLabel(int identifier, int name, ByteBuffer label) {
    }

    public static void glPushDebugGroup(int source, int id, CharSequence message) {
    }

    public static void glPushDebugGroup(int source, int id, ByteBuffer message) {
    }
}
