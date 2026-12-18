package me.cortex.voxy.client.core.gl.vgl;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import me.cortex.voxy.client.mixin.minecraft.vulkan.AccessorVulkanCommandEncoder;
import me.cortex.voxy.client.mixin.minecraft.vulkan.AccessorVulkanRenderPass;
import me.cortex.voxy.common.Logger;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.VK12.*;

/**
 * Core state shared by the voxy vulkan backend: access to minecraft's device and command encoder,
 * suspension of minecraft's active render pass, barrier tracking, staging memory and fences.
 *
 * All voxy commands are recorded directly into minecraft's current command buffer so they are ordered
 * correctly with respect to minecraft's own work.
 */
public final class VkCtx {
    private VkCtx() {}

    static VulkanDevice device;
    static VkDevice vk;
    static long vma;
    private static VulkanCommandEncoder enc;
    private static AccessorVulkanCommandEncoder encA;

    static synchronized void init() {
        if (device != null) return;
        device = VoxyGpuBackend.vulkanDevice();
        vk = device.vkDevice();
        vma = device.vma();
        enc = device.createCommandEncoder();
        encA = (AccessorVulkanCommandEncoder) enc;
    }

    static void ensureInit() {
        if (device == null) init();
    }

    //==================== Minecraft render pass suspension
    private static RenderPassDescriptor mcPassDesc;
    private static boolean suspended;

    public static void onMcRenderPassBegin(RenderPassDescriptor descriptor) {
        mcPassDesc = descriptor;
        if (suspended) {
            Logger.error("Minecraft began a render pass while voxy had one suspended");
            suspended = false;
        }
    }

    private static void suspendMcPass() {
        if (mcPassDesc == null) {
            throw new IllegalStateException("Voxy cannot record work inside an unknown minecraft render pass");
        }
        if (mcPassDesc.layout().subpasses().size() != 1) {
            throw new IllegalStateException("Voxy cannot suspend a minecraft render pass with multiple subpasses");
        }
        try (var stack = MemoryStack.stackPush()) {
            vkCmdEndRenderPass2(encA.voxy$currentCommandBuffer(), VkSubpassEndInfo.calloc(stack).sType$Default());
        }
        suspended = true;
    }

    /**
     * Resumes minecraft's render pass if voxy suspended it, restoring the render state minecraft expects
     */
    public static void resumeMcPass() {
        if (!suspended) {
            //Voxy may have drawn while minecraft had no render pass open (e.g. into an offscreen target from a GUI
            // screen): its own dynamic rendering must still be closed before minecraft records anything else
            closeForMinecraft();
            return;
        }
        endRendering();
        var cb = encA.voxy$currentCommandBuffer();
        barrier(cb);
        suspended = false;

        var desc = mcPassDesc;
        try (var stack = MemoryStack.stackPush()) {
            List<RenderPassDescriptor.Attachment> attachments = new ArrayList<>(desc.attachments().size());
            for (var att : desc.attachments()) {
                attachments.add(new RenderPassDescriptor.Attachment(att.textureView(), true, att.store(), null));
            }
            long renderPass = device.renderpassCache().getRenderPass(desc.layout(), attachments);

            int width = attachments.getFirst().textureView().getWidth(0);
            int height = attachments.getFirst().textureView().getHeight(0);
            LongBuffer views = stack.callocLong(attachments.size());
            for (int i = 0; i < attachments.size(); i++) {
                views.put(i, ((VulkanGpuTextureView) attachments.get(i).textureView()).vkImageView());
            }
            var fbci = VkFramebufferCreateInfo.calloc(stack).sType$Default()
                    .renderPass(renderPass)
                    .pAttachments(views)
                    .width(width)
                    .height(height)
                    .layers(1);
            LongBuffer pFb = stack.callocLong(1);
            check(vkCreateFramebuffer(vk, fbci, null, pFb), "vkCreateFramebuffer");
            long framebuffer = pFb.get(0);
            destroyLater(() -> vkDestroyFramebuffer(vk, framebuffer, null));

            var area = desc.renderArea();
            var rect = VkRect2D.calloc(stack);
            rect.offset().set(area.x(), area.y());
            rect.extent().set(area.width(), area.height());
            var begin = VkRenderPassBeginInfo.calloc(stack).sType$Default()
                    .renderPass(renderPass)
                    .framebuffer(framebuffer)
                    .renderArea(rect)
                    .pClearValues(VkClearValue.calloc(attachments.size(), stack));
            vkCmdBeginRenderPass2(cb, begin, VkSubpassBeginInfo.calloc(stack).sType$Default().contents(VK_SUBPASS_CONTENTS_INLINE));

            //Restore the dynamic and bound state of minecraft's render pass
            var pass = (AccessorVulkanRenderPass) encA.voxy$currentRenderPass();
            if (pass != null) {
                var viewport = VkViewport.calloc(1, stack)
                        .x(0).y(0)
                        .width(pass.voxy$outputWidth()).height(pass.voxy$outputHeight())
                        .minDepth(0).maxDepth(1);
                vkCmdSetViewport(cb, 0, viewport);
                var scissor = VkRect2D.calloc(1, stack);
                var ra = pass.voxy$renderArea();
                if (ra != null) {
                    scissor.offset().set(ra.x(), ra.y());
                    scissor.extent().set(ra.width(), ra.height());
                } else {
                    scissor.extent().set(pass.voxy$outputWidth(), pass.voxy$outputHeight());
                }
                vkCmdSetScissor(cb, 0, scissor);
                var pipeline = pass.voxy$pipeline();
                if (pipeline != null) {
                    vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.vkPipeline());
                }
                pass.voxy$setAnyDescriptorDirty(true);
            }
        }
    }

    public static boolean isSuspended() {
        return suspended;
    }

    /**
     * @return the command buffer to record voxy commands into, ensuring minecraft is not inside a render pass
     */
    static VkCommandBuffer cmd() {
        ensureInit();
        if (encA.voxy$currentRenderPass() != null) {
            if (!suspended) {
                suspendMcPass();
            }
            return encA.voxy$currentCommandBuffer();
        }
        inVoxyCmd = true;
        try {
            return encA.voxy$commandBuffer();
        } finally {
            inVoxyCmd = false;
        }
    }

    private static boolean inVoxyCmd;

    /**
     * Called whenever minecraft fetches its command buffer to record work outside a render pass (clears, copies,
     * buffer writes, barriers, beginning a render pass). Voxy's dynamic rendering must not still be open then.
     */
    public static void onMcCommandBuffer() {
        if (!inVoxyCmd) closeForMinecraft();
    }

    private static void closeForMinecraft() {
        if (activeRendering == null) return;
        var cb = activeRenderingCmd;
        endRendering();
        barrier(cb);
    }

    /**
     * Command buffer that is executed before the main command buffer of the current submit, used for initial image layout transitions
     */
    static VkCommandBuffer initCmd() {
        ensureInit();
        return encA.voxy$objectInitCommandBuffer();
    }

    //==================== Dynamic rendering (voxy's own render passes)
    static VkState.Target activeRendering;
    static VkCommandBuffer activeRenderingCmd;

    static void endRendering() {
        if (activeRendering != null) {
            KHRDynamicRendering.vkCmdEndRenderingKHR(activeRenderingCmd);
            activeRendering = null;
            activeRenderingCmd = null;
        }
    }

    //==================== Barriers
    // A full memory barrier is emitted at every boundary of voxy work (before each dispatch, transfer and dynamic
    // rendering). Tracking "dirty" writes is not enough: minecraft records its own commands into the same command
    // buffer between voxy calls, and work from previous submits needs a memory dependency too. Missing that made
    // translucent (water) geometry flicker over terrain since the GPU built draw commands read stale data.

    static void barrier(VkCommandBuffer cb) {
        try (var stack = MemoryStack.stackPush()) {
            var mb = VkMemoryBarrier2.calloc(1, stack).sType$Default()
                    .srcStageMask(VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT)
                    .srcAccessMask(VK13.VK_ACCESS_2_MEMORY_WRITE_BIT)
                    .dstStageMask(VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT | VK13.VK_PIPELINE_STAGE_2_HOST_BIT)
                    .dstAccessMask(VK13.VK_ACCESS_2_MEMORY_READ_BIT | VK13.VK_ACCESS_2_MEMORY_WRITE_BIT | VK13.VK_ACCESS_2_HOST_READ_BIT);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cb, VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(mb));
        }
    }

    /**
     * Gets the command buffer for a non rendering command (transfer, dispatch etc), ending any active rendering and
     * emitting a barrier if previous commands could have written memory
     */
    static VkCommandBuffer outsideRendering() {
        var cb = cmd();
        endRendering();
        barrier(cb);
        return cb;
    }

    //==================== Submits and fences
    static long currentSubmitIndex() {
        ensureInit();
        return encA.voxy$currentSubmitIndex();
    }

    static long completedSubmitIndex() {
        ensureInit();
        try (var stack = MemoryStack.stackPush()) {
            var p = stack.callocLong(1);
            check(vkGetSemaphoreCounterValue(vk, encA.voxy$submitSemaphore(), p), "vkGetSemaphoreCounterValue");
            return p.get(0);
        }
    }

    static boolean waitSubmit(long index, long timeoutNs) {
        if (completedSubmitIndex() >= index) return true;
        if (index >= currentSubmitIndex()) return false;//Not submitted yet, cannot wait
        try (var stack = MemoryStack.stackPush()) {
            var info = VkSemaphoreWaitInfo.calloc(stack).sType$Default()
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(encA.voxy$submitSemaphore()))
                    .pValues(stack.longs(index));
            int res = vkWaitSemaphores(vk, info, timeoutNs);
            if (res == VK_TIMEOUT) return false;
            check(res, "vkWaitSemaphores");
            return true;
        }
    }

    private static boolean warnedFinish;
    /**
     * Submits all recorded work and waits for it to complete, only possible outside of minecraft render passes
     */
    static boolean finish() {
        ensureInit();
        if (suspended || encA.voxy$currentRenderPass() != null) {
            if (!warnedFinish) {
                warnedFinish = true;
                Logger.warn("Voxy requested a GPU sync inside a render pass on vulkan, this is not possible and was skipped");
            }
            return false;
        }
        endRendering();
        long idx = currentSubmitIndex();
        enc.submit();
        waitSubmit(idx, Long.MAX_VALUE);
        return true;
    }

    static void destroyLater(Runnable runnable) {
        ensureInit();
        enc.queueForDestroy(runnable::run);
    }

    //==================== Memory
    record BufferAlloc(long buffer, long allocation, long mapped) {}

    static final int ALL_BUFFER_USAGE = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT |
            VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_INDEX_BUFFER_BIT |
            VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT;

    /**
     * @param hostAccess 0 = device local, 1 = host sequential write (upload), 2 = host random access (readback)
     */
    static BufferAlloc createBuffer(long size, int usage, int hostAccess) {
        ensureInit();
        try (var stack = MemoryStack.stackPush()) {
            var bci = VkBufferCreateInfo.calloc(stack).sType$Default()
                    .size(Math.max(size, 4))
                    .usage(usage)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            var aci = VmaAllocationCreateInfo.calloc(stack);
            if (hostAccess == 0) {
                aci.usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
            } else {
                aci.usage(Vma.VMA_MEMORY_USAGE_AUTO)
                        .flags(Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT | (hostAccess == 1 ? Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT : Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT))
                        .requiredFlags(VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            }
            LongBuffer pBuf = stack.callocLong(1);
            PointerBuffer pAlloc = stack.callocPointer(1);
            var info = VmaAllocationInfo.calloc(stack);
            check(Vma.vmaCreateBuffer(vma, bci, aci, pBuf, pAlloc, info), "vmaCreateBuffer of size " + size);
            return new BufferAlloc(pBuf.get(0), pAlloc.get(0), hostAccess == 0 ? 0 : info.pMappedData());
        }
    }

    static void destroyBufferLater(BufferAlloc alloc) {
        destroyLater(() -> Vma.vmaDestroyBuffer(vma, alloc.buffer, alloc.allocation));
    }

    //Staging memory for uploads of client memory, lives until the submit it was used in completes
    record Staging(long buffer, long offset, long ptr) {}
    private static final long STAGING_CHUNK = 8 << 20;
    private static BufferAlloc stagingChunk;
    private static long stagingOffset;

    static Staging staging(long size) {
        return staging(size, 16);
    }

    //Staging memory is also usable as a uniform buffer, align must be a power of two <= 256
    static Staging staging(long size, long align) {
        size = (size + 15) & ~15L;
        stagingOffset = (stagingOffset + align - 1) & -align;
        if (size > STAGING_CHUNK / 2) {
            var alloc = createBuffer(size, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, 1);
            destroyBufferLater(alloc);
            return new Staging(alloc.buffer, 0, alloc.mapped);
        }
        if (stagingChunk == null || stagingOffset + size > STAGING_CHUNK) {
            if (stagingChunk != null) {
                destroyBufferLater(stagingChunk);
            }
            stagingChunk = createBuffer(STAGING_CHUNK, VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, 1);
            stagingOffset = 0;
        }
        var res = new Staging(stagingChunk.buffer, stagingOffset, stagingChunk.mapped + stagingOffset);
        stagingOffset += size;
        return res;
    }

    static void check(int result, String what) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException("Vulkan call " + what + " failed with " + result);
        }
    }
}
