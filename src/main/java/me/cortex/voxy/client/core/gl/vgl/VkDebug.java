package me.cortex.voxy.client.core.gl.vgl;

import me.cortex.voxy.common.Logger;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferImageCopy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Debug tooling for the vulkan emulation, all of it inactive unless -Dvoxy.vulkan.debug=true
 * <ul>
 *     <li>Every 120 frames, logs the draws (per program and framebuffer) and dispatches (per program) of a frame</li>
 *     <li>Logs which shader files make up each program, and writes the translated GLSL of each program to the dump directory</li>
 *     <li>Dumps a frame when the file {@code trigger} appears in the dump directory, or at frame -Dvoxy.vulkan.dumpFrame=N:
 *     every voxy texture (level 0, plus stencil) is written as a .ppm, and the indirect arguments of each indirect
 *     draw/dispatch and the pipeline state of each draw are logged</li>
 * </ul>
 * The dump directory is set with -Dvoxy.vulkan.dumpDir (default voxy-vk-dump in the game directory)
 */
public final class VkDebug {
    private VkDebug() {}

    public static final boolean ENABLED = Boolean.getBoolean("voxy.vulkan.debug");
    private static final Map<String, Integer> COUNTS = new TreeMap<>();
    private static int frame;

    public static void count(String what) {
        if (ENABLED) COUNTS.merge(what, 1, Integer::sum);
    }

    private static final int DUMP_FRAME = Integer.getInteger("voxy.vulkan.dumpFrame", -1);
    private static final Path DUMP_DIR = Path.of(System.getProperty("voxy.vulkan.dumpDir", "voxy-vk-dump"));
    private record Pending(String file, VkCtx.BufferAlloc buf, int w, int h, int vkFormat, int aspect) {}
    private static final List<Pending> PENDING = new ArrayList<>();
    private record Peek(String label, VkCtx.BufferAlloc buf, int words) {}
    private static final List<Peek> PEEKS = new ArrayList<>();
    private static boolean dumpingThisFrame;

    public static boolean dumping() {
        return dumpingThisFrame;
    }

    /**
     * When dumping, records a copy of part of a buffer at this point in the command stream and logs it once complete
     */
    static void peek(String label, long vkBuffer, long offset, int bytes) {
        if (!dumpingThisFrame) return;
        boolean wasRendering = VkCtx.activeRendering != null;
        var cb = VkCtx.outsideRendering();
        VkCtx.barrier(cb);
        var buf = VkCtx.createBuffer(bytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 2);
        try (var stack = MemoryStack.stackPush()) {
            var region = org.lwjgl.vulkan.VkBufferCopy.calloc(1, stack).srcOffset(offset).dstOffset(0).size(bytes);
            vkCmdCopyBuffer(cb, vkBuffer, buf.buffer(), region);
        }
        VkCtx.dirty = true;
        PEEKS.add(new Peek(label, buf, bytes / 4));
    }
    private static long pendingSubmit = -1;

    /**
     * Called while voxy's commands for the frame are recorded and minecraft's pass is suspended
     */
    public static void beforeResume() {
        if (!ENABLED) return;
        boolean trigger = dumpingThisFrame;
        if (dumpingThisFrame) {
            try { Files.deleteIfExists(DUMP_DIR.resolve("trigger")); } catch (IOException ignored) {}
        }
        if (trigger) {
            var cb = VkCtx.outsideRendering();
            VkCtx.barrier(cb);
            dumpingThisFrame = false;
            for (var tex : VkObjects.TEXTURES.values()) {
                if (!tex.allocated() || tex.parent != null || tex.width < 16 || tex.height < 16) continue;
                int aspect = (tex.aspect & VK_IMAGE_ASPECT_COLOR_BIT) != 0 ? VK_IMAGE_ASPECT_COLOR_BIT : VK_IMAGE_ASPECT_DEPTH_BIT;
                int texel = 4;
                if (tex.vkFormat == VK_FORMAT_R32G32_UINT || tex.vkFormat == VK_FORMAT_R32G32_SFLOAT) texel = 8;
                if (tex.vkFormat == VK_FORMAT_R32G32B32A32_UINT || tex.vkFormat == VK_FORMAT_R32G32B32A32_SFLOAT) texel = 16;
                if (tex.vkFormat == VK_FORMAT_R8_UNORM) texel = 1;
                if (tex.vkFormat == VK_FORMAT_R16G16B16A16_SFLOAT) texel = 8;
                var buf = VkCtx.createBuffer((long) tex.width * tex.height * texel, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 2);
                try (var stack = MemoryStack.stackPush()) {
                    var region = VkBufferImageCopy.calloc(1, stack);
                    region.imageSubresource().set(aspect, 0, 0, 1);
                    region.imageExtent().set(tex.width, tex.height, 1);
                    vkCmdCopyImageToBuffer(cb, tex.image, VK_IMAGE_LAYOUT_GENERAL, buf.buffer(), region);
                }
                if ((tex.aspect & VK_IMAGE_ASPECT_STENCIL_BIT) != 0) {
                    var sbuf = VkCtx.createBuffer((long) tex.width * tex.height, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 2);
                    try (var stack = MemoryStack.stackPush()) {
                        var region = VkBufferImageCopy.calloc(1, stack);
                        region.imageSubresource().set(VK_IMAGE_ASPECT_STENCIL_BIT, 0, 0, 1);
                        region.imageExtent().set(tex.width, tex.height, 1);
                        vkCmdCopyImageToBuffer(cb, tex.image, VK_IMAGE_LAYOUT_GENERAL, sbuf.buffer(), region);
                    }
                    PENDING.add(new Pending("tex" + tex.name + "_stencil", sbuf, tex.width, tex.height, tex.vkFormat, VK_IMAGE_ASPECT_STENCIL_BIT));
                }
                PENDING.add(new Pending("tex" + tex.name + (tex.external ? "_mc" : "") + "_f" + tex.vkFormat + "_" + tex.width + "x" + tex.height, buf, tex.width, tex.height, tex.vkFormat, aspect));
            }
            VkCtx.dirty = true;
            pendingSubmit = VkCtx.currentSubmitIndex();
            Logger.info("[vk debug] dumping " + PENDING.size() + " textures");
        }
        if (pendingSubmit >= 0 && VkCtx.completedSubmitIndex() >= pendingSubmit) {
            try {
                Files.createDirectories(DUMP_DIR);
                for (var p : PENDING) {
                    write(p);
                }
                for (var p : PEEKS) {
                    StringBuilder sb = new StringBuilder("[vk debug] peek " + p.label + ":");
                    for (int i = 0; i < p.words; i++) {
                        int v = MemoryUtil.memGetInt(p.buf.mapped() + i * 4L);
                        if (p.words > 64) {
                            if (v != 0) sb.append(' ').append(i).append(':').append(Integer.toUnsignedString(v));
                        } else {
                            sb.append(' ').append(p.words == 64 ? Float.toString(Float.intBitsToFloat(v)) + "/" : "").append(Integer.toUnsignedString(v));
                        }
                    }
                    Logger.info(sb.toString());
                    VkCtx.destroyBufferLater(p.buf);
                }
                PEEKS.clear();
            } catch (IOException e) {
                Logger.error("Failed to dump textures", e);
            }
            Logger.info("[vk debug] dumped textures to " + DUMP_DIR.toAbsolutePath());
            PENDING.clear();
            pendingSubmit = -1;
        }
    }

    private static void write(Pending p) throws IOException {
        int n = p.w * p.h;
        byte[] rgb = new byte[n * 3];
        long ptr = p.buf.mapped();
        String info;
        if (p.aspect == VK_IMAGE_ASPECT_STENCIL_BIT) {
            int[] hist = new int[256];
            for (int i = 0; i < n; i++) {
                int v = MemoryUtil.memGetByte(ptr + i) & 0xFF;
                hist[v]++;
                rgb[i * 3] = rgb[i * 3 + 1] = rgb[i * 3 + 2] = (byte) (v * 100);
            }
            StringBuilder sb = new StringBuilder("stencil histogram");
            for (int i = 0; i < 256; i++) if (hist[i] != 0) sb.append(' ').append(i).append('=').append(hist[i]);
            info = sb.toString();
        } else if (p.aspect == VK_IMAGE_ASPECT_DEPTH_BIT || p.vkFormat == VK_FORMAT_R32_SFLOAT) {
            float[] vals = new float[n];
            float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                float v;
                if (p.vkFormat == VK_FORMAT_D24_UNORM_S8_UINT || p.vkFormat == VK_FORMAT_X8_D24_UNORM_PACK32) {
                    v = (MemoryUtil.memGetInt(ptr + i * 4L) & 0xFFFFFF) / (float) 0xFFFFFF;
                } else {
                    v = MemoryUtil.memGetFloat(ptr + i * 4L);
                }
                vals[i] = v;
                min = Math.min(min, v);
                max = Math.max(max, v);
            }
            for (int i = 0; i < n; i++) {
                byte b = (byte) (max > min ? (int) ((vals[i] - min) / (max - min) * 255) : 128);
                rgb[i * 3] = rgb[i * 3 + 1] = rgb[i * 3 + 2] = b;
            }
            info = "depth min " + min + " max " + max;
        } else {
            int texel = 4;
            for (int i = 0; i < n; i++) {
                int v = MemoryUtil.memGetInt(ptr + i * (long) texel);
                rgb[i * 3] = (byte) v;
                rgb[i * 3 + 1] = (byte) (v >> 8);
                rgb[i * 3 + 2] = (byte) (v >> 16);
            }
            info = "first texel 0x" + Integer.toHexString(MemoryUtil.memGetInt(ptr));
        }
        byte[] header = ("P6\n" + p.w + " " + p.h + "\n255\n").getBytes();
        byte[] out = new byte[header.length + rgb.length];
        System.arraycopy(header, 0, out, 0, header.length);
        System.arraycopy(rgb, 0, out, header.length, rgb.length);
        Files.write(DUMP_DIR.resolve(p.file + ".ppm"), out);
        Logger.info("[vk debug] " + p.file + ": " + info);
        VkCtx.destroyBufferLater(p.buf);
    }

    static void note(String msg) {
        Logger.info("[vk debug] note " + msg);
    }

    static void dumpSource(String file, String source) {
        try {
            Files.createDirectories(DUMP_DIR.resolve("shaders"));
            Files.writeString(DUMP_DIR.resolve("shaders").resolve(file), source);
        } catch (IOException e) {
            Logger.error("Failed to dump shader", e);
        }
    }

    public static void endFrame() {
        if (!ENABLED) return;
        //Peeks are taken during the frame after the trigger was seen
        if (pendingSubmit < 0 && (frame + 1 == DUMP_FRAME || (frame % 30 == 29 && Files.exists(DUMP_DIR.resolve("trigger"))))) {
            dumpingThisFrame = true;
        }
        if ((frame++ % 120) == 0) {
            Logger.info("[vk debug] frame " + frame + ": " + COUNTS);
        }
        COUNTS.clear();
    }
}
