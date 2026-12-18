package me.cortex.voxy.client.core.gl.vgl;

import me.cortex.voxy.client.core.gl.vgl.VkObjects.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.opengl.GL46C.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Emulated GL context state, and its translation into vulkan pipelines, render passes and descriptors
 */
final class VkState {
    private VkState() {}

    //==================== Fixed function state
    static boolean depthTest, stencilTest, blend, cullFace;
    static int depthFunc = GL_LESS;
    static boolean depthMask = true;
    static int stencilFunc = GL_ALWAYS, stencilRef = 0, stencilValueMask = 0xFF, stencilWriteMask = 0xFF;
    static int stencilFail = GL_KEEP, stencilDepthFail = GL_KEEP, stencilPass = GL_KEEP;
    static int blendSrcRGB = GL_ONE, blendDstRGB = GL_ZERO, blendSrcA = GL_ONE, blendDstA = GL_ZERO;
    static int blendEqRGB = GL_FUNC_ADD, blendEqA = GL_FUNC_ADD;
    static int colorMask = 0xF;
    static int frontFace = GL_CCW;
    static int cullFaceMode = GL_BACK;
    static int polygonMode = GL_FILL;
    static final int[] viewport = new int[4];

    //==================== Bindings
    static int program;
    static int drawFramebuffer, readFramebuffer;
    static int vao;
    static int noVaoElementBuffer;
    static int drawIndirectBuffer, dispatchIndirectBuffer, parameterBuffer, pixelPackBuffer, pixelUnpackBuffer, genericUniformBuffer, genericStorageBuffer, arrayBuffer, copyReadBuffer, copyWriteBuffer;

    static final int MAX_UBO = 16, MAX_SSBO = 48, MAX_TEX = 32, MAX_IMG = 16;
    static final int[] uboBuf = new int[MAX_UBO];
    static final long[] uboOff = new long[MAX_UBO], uboSize = new long[MAX_UBO];
    static final int[] ssboBuf = new int[MAX_SSBO];
    static final long[] ssboOff = new long[MAX_SSBO], ssboSize = new long[MAX_SSBO];
    static final int[] texUnit = new int[MAX_TEX];
    static final int[] samplerUnit = new int[MAX_TEX];
    static final int[] imgTex = new int[MAX_IMG], imgLevel = new int[MAX_IMG], imgFormat = new int[MAX_IMG];

    //Pixel store
    static int unpackRowLength, unpackSkipRows, unpackSkipPixels, unpackAlignment = 4;
    static int packRowLength, packSkipRows, packSkipPixels, packAlignment = 4;

    static int elementBuffer() {
        if (vao != 0) {
            return VkObjects.VAOS.get(vao).elementBuffer;
        }
        return noVaoElementBuffer;
    }

    //==================== Translation helpers
    static int compareOp(int gl) {
        return switch (gl) {
            case GL_NEVER -> VK_COMPARE_OP_NEVER;
            case GL_LESS -> VK_COMPARE_OP_LESS;
            case GL_EQUAL -> VK_COMPARE_OP_EQUAL;
            case GL_LEQUAL -> VK_COMPARE_OP_LESS_OR_EQUAL;
            case GL_GREATER -> VK_COMPARE_OP_GREATER;
            case GL_NOTEQUAL -> VK_COMPARE_OP_NOT_EQUAL;
            case GL_GEQUAL -> VK_COMPARE_OP_GREATER_OR_EQUAL;
            default -> VK_COMPARE_OP_ALWAYS;
        };
    }

    static int stencilOp(int gl) {
        return switch (gl) {
            case GL_ZERO -> VK_STENCIL_OP_ZERO;
            case GL_REPLACE -> VK_STENCIL_OP_REPLACE;
            case GL_INCR -> VK_STENCIL_OP_INCREMENT_AND_CLAMP;
            case GL_DECR -> VK_STENCIL_OP_DECREMENT_AND_CLAMP;
            case GL_INVERT -> VK_STENCIL_OP_INVERT;
            case GL_INCR_WRAP -> VK_STENCIL_OP_INCREMENT_AND_WRAP;
            case GL_DECR_WRAP -> VK_STENCIL_OP_DECREMENT_AND_WRAP;
            default -> VK_STENCIL_OP_KEEP;
        };
    }

    static int blendFactor(int gl) {
        return switch (gl) {
            case GL_ZERO -> VK_BLEND_FACTOR_ZERO;
            case GL_ONE -> VK_BLEND_FACTOR_ONE;
            case GL_SRC_COLOR -> VK_BLEND_FACTOR_SRC_COLOR;
            case GL_ONE_MINUS_SRC_COLOR -> VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
            case GL_DST_COLOR -> VK_BLEND_FACTOR_DST_COLOR;
            case GL_ONE_MINUS_DST_COLOR -> VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
            case GL_SRC_ALPHA -> VK_BLEND_FACTOR_SRC_ALPHA;
            case GL_ONE_MINUS_SRC_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            case GL_DST_ALPHA -> VK_BLEND_FACTOR_DST_ALPHA;
            case GL_ONE_MINUS_DST_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
            case GL_CONSTANT_COLOR -> VK_BLEND_FACTOR_CONSTANT_COLOR;
            case GL_ONE_MINUS_CONSTANT_COLOR -> VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_COLOR;
            case GL_CONSTANT_ALPHA -> VK_BLEND_FACTOR_CONSTANT_ALPHA;
            case GL_ONE_MINUS_CONSTANT_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_ALPHA;
            case GL_SRC_ALPHA_SATURATE -> VK_BLEND_FACTOR_SRC_ALPHA_SATURATE;
            case GL_SRC1_COLOR -> VK_BLEND_FACTOR_SRC1_COLOR;
            case GL_ONE_MINUS_SRC1_COLOR -> VK_BLEND_FACTOR_ONE_MINUS_SRC1_COLOR;
            case GL_SRC1_ALPHA -> VK_BLEND_FACTOR_SRC1_ALPHA;
            case GL_ONE_MINUS_SRC1_ALPHA -> VK_BLEND_FACTOR_ONE_MINUS_SRC1_ALPHA;
            default -> throw new IllegalArgumentException("Unknown blend factor " + gl);
        };
    }

    static int blendOp(int gl) {
        return switch (gl) {
            case GL_FUNC_SUBTRACT -> VK_BLEND_OP_SUBTRACT;
            case GL_FUNC_REVERSE_SUBTRACT -> VK_BLEND_OP_REVERSE_SUBTRACT;
            case GL_MIN -> VK_BLEND_OP_MIN;
            case GL_MAX -> VK_BLEND_OP_MAX;
            default -> VK_BLEND_OP_ADD;
        };
    }

    static int topology(int glMode) {
        return switch (glMode) {
            case GL_POINTS -> VK_PRIMITIVE_TOPOLOGY_POINT_LIST;
            case GL_LINES -> VK_PRIMITIVE_TOPOLOGY_LINE_LIST;
            case GL_LINE_STRIP -> VK_PRIMITIVE_TOPOLOGY_LINE_STRIP;
            case GL_TRIANGLE_STRIP -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP;
            case GL_TRIANGLE_FAN -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_FAN;
            default -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
        };
    }

    static int indexType(int glType) {
        return switch (glType) {
            case GL_UNSIGNED_BYTE -> EXTIndexTypeUint8.VK_INDEX_TYPE_UINT8_EXT;
            case GL_UNSIGNED_SHORT -> VK_INDEX_TYPE_UINT16;
            default -> VK_INDEX_TYPE_UINT32;
        };
    }

    static int indexSize(int glType) {
        return switch (glType) {
            case GL_UNSIGNED_BYTE -> 1;
            case GL_UNSIGNED_SHORT -> 2;
            default -> 4;
        };
    }

    //==================== Rendering (voxy's own dynamic render passes)
    static final class Target {
        final int fb, version;
        final int width, height;
        final List<Integer> colorFormats;
        final int depthFormat, stencilFormat;

        Target(int fb, int version, int width, int height, List<Integer> colorFormats, int depthFormat, int stencilFormat) {
            this.fb = fb;
            this.version = version;
            this.width = width;
            this.height = height;
            this.colorFormats = colorFormats;
            this.depthFormat = depthFormat;
            this.stencilFormat = stencilFormat;
        }
    }

    static Target ensureRendering(VkCommandBuffer cb) {
        var fb = VkObjects.FRAMEBUFFERS.get(drawFramebuffer);
        if (fb == null) {
            throw new IllegalStateException("Voxy vulkan backend cannot draw to framebuffer " + drawFramebuffer);
        }
        var active = VkCtx.activeRendering;
        if (active != null && active.fb == fb.name && active.version == fb.version) {
            return active;
        }
        VkCtx.endRendering();
        if (VkCtx.dirty) {
            VkCtx.barrier(cb);
        }

        try (var stack = MemoryStack.stackPush()) {
            int width = Integer.MAX_VALUE, height = Integer.MAX_VALUE;
            int n = fb.drawBuffers.length;
            var colors = VkRenderingAttachmentInfo.calloc(n, stack);
            List<Integer> colorFormats = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                var att = colors.get(i).sType$Default();
                int db = fb.drawBuffers[i];
                if (db == GL_NONE) {
                    colorFormats.add(VK_FORMAT_UNDEFINED);
                    continue;
                }
                int idx = db - GL_COLOR_ATTACHMENT0;
                int texName = fb.colorTex[idx];
                if (texName == 0) {
                    colorFormats.add(VK_FORMAT_UNDEFINED);
                    continue;
                }
                var tex = VkObjects.tex(texName);
                int lvl = fb.colorLevel[idx];
                att.imageView(tex.attachmentView(lvl))
                        .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
                colorFormats.add(tex.vkFormat);
                width = Math.min(width, tex.levelWidth(lvl));
                height = Math.min(height, tex.levelHeight(lvl));
            }

            int depthFormat = VK_FORMAT_UNDEFINED, stencilFormat = VK_FORMAT_UNDEFINED;
            VkRenderingAttachmentInfo depth = null, stencil = null;
            if (fb.depthTex != 0) {
                var tex = VkObjects.tex(fb.depthTex);
                depth = VkRenderingAttachmentInfo.calloc(stack).sType$Default()
                        .imageView(tex.attachmentView(fb.depthLevel))
                        .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
                depthFormat = tex.vkFormat;
                width = Math.min(width, tex.levelWidth(fb.depthLevel));
                height = Math.min(height, tex.levelHeight(fb.depthLevel));
                if (fb.stencilTex == fb.depthTex && (tex.aspect & VK_IMAGE_ASPECT_STENCIL_BIT) != 0) {
                    stencil = depth;
                    stencilFormat = tex.vkFormat;
                }
            }
            if (fb.stencilTex != 0 && stencil == null) {
                var tex = VkObjects.tex(fb.stencilTex);
                stencil = VkRenderingAttachmentInfo.calloc(stack).sType$Default()
                        .imageView(tex.attachmentView(fb.stencilLevel))
                        .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
                stencilFormat = tex.vkFormat;
                width = Math.min(width, tex.levelWidth(fb.stencilLevel));
                height = Math.min(height, tex.levelHeight(fb.stencilLevel));
            }
            if (width == Integer.MAX_VALUE) {
                throw new IllegalStateException("Framebuffer " + fb.name + " has no attachments");
            }

            var info = VkRenderingInfo.calloc(stack).sType$Default()
                    .layerCount(1)
                    .pColorAttachments(colors)
                    .pDepthAttachment(depth)
                    .pStencilAttachment(stencil);
            info.renderArea().offset().set(0, 0);
            info.renderArea().extent().set(width, height);
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cb, info);

            var target = new Target(fb.name, fb.version, width, height, List.copyOf(colorFormats), depthFormat, stencilFormat);
            VkCtx.activeRendering = target;
            VkCtx.activeRenderingCmd = cb;
            return target;
        }
    }

    //==================== Graphics pipelines
    record PipelineKey(int topology, int polygonMode, boolean cull, int cullMode, int frontFace,
                       boolean depthTest, boolean depthWrite, int depthFunc,
                       boolean stencilTest, int stencilFunc, int stencilRef, int stencilReadMask, int stencilWriteMask,
                       int stencilFail, int stencilDepthFail, int stencilPass,
                       boolean blend, int srcRGB, int dstRGB, int srcA, int dstA, int eqRGB, int eqA, int colorMask,
                       List<Integer> colorFormats, int depthFormat, int stencilFormat) {}

    static PipelineKey currentKey(int glMode, Target target) {
        boolean hasDepth = target.depthFormat != VK_FORMAT_UNDEFINED;
        boolean hasStencil = target.stencilFormat != VK_FORMAT_UNDEFINED;
        boolean st = stencilTest && hasStencil;
        return new PipelineKey(topology(glMode), polygonMode, cullFace, cullFaceMode, frontFace,
                depthTest && hasDepth, depthTest && hasDepth && depthMask, depthFunc,
                st, st ? stencilFunc : 0, st ? stencilRef : 0, st ? stencilValueMask : 0, st ? stencilWriteMask : 0,
                st ? stencilFail : 0, st ? stencilDepthFail : 0, st ? stencilPass : 0,
                blend, blend ? blendSrcRGB : 0, blend ? blendDstRGB : 0, blend ? blendSrcA : 0, blend ? blendDstA : 0,
                blend ? blendEqRGB : 0, blend ? blendEqA : 0, colorMask,
                target.colorFormats, target.depthFormat, target.stencilFormat);
    }

    static long graphicsPipeline(Program program, PipelineKey key) {
        Long existing = program.graphicsPipelines.get(key);
        if (existing != null) return existing;
        try (var stack = MemoryStack.stackPush()) {
            var stages = VkPipelineShaderStageCreateInfo.calloc(program.modules.size(), stack);
            var entry = stack.UTF8("main");
            for (int i = 0; i < program.modules.size(); i++) {
                long[] m = program.modules.get(i);
                stages.get(i).sType$Default().stage((int) m[0]).module(m[1]).pName(entry);
            }
            var vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();
            var inputAssembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack).sType$Default().topology(key.topology);
            var viewportState = VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default().viewportCount(1).scissorCount(1);
            int polygon = VK_POLYGON_MODE_FILL;
            if (key.polygonMode == GL_LINE && VkFeatures.hasWireframe(VkCtx.device)) polygon = VK_POLYGON_MODE_LINE;
            var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack).sType$Default()
                    .polygonMode(polygon)
                    .cullMode(!key.cull ? VK_CULL_MODE_NONE : switch (key.cullMode) {
                        case GL_FRONT -> VK_CULL_MODE_FRONT_BIT;
                        case GL_FRONT_AND_BACK -> VK_CULL_MODE_FRONT_AND_BACK;
                        default -> VK_CULL_MODE_BACK_BIT;
                    })
                    //Minecraft's vulkan backend renders without a y flip, this mirrors the winding compared to GL
                    .frontFace(key.frontFace == GL_CCW ? VK_FRONT_FACE_CLOCKWISE : VK_FRONT_FACE_COUNTER_CLOCKWISE)
                    .lineWidth(1.0f);
            var multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default().rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
            var depthStencil = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default()
                    .depthTestEnable(key.depthTest)
                    .depthWriteEnable(key.depthWrite)
                    .depthCompareOp(key.depthTest ? compareOp(key.depthFunc) : VK_COMPARE_OP_ALWAYS)
                    .stencilTestEnable(key.stencilTest);
            if (key.stencilTest) {
                for (var face : new VkStencilOpState[]{depthStencil.front(), depthStencil.back()}) {
                    face.failOp(stencilOp(key.stencilFail))
                            .depthFailOp(stencilOp(key.stencilDepthFail))
                            .passOp(stencilOp(key.stencilPass))
                            .compareOp(compareOp(key.stencilFunc))
                            .compareMask(key.stencilReadMask)
                            .writeMask(key.stencilWriteMask)
                            .reference(key.stencilRef);
                }
            }
            int colorCount = key.colorFormats.size();
            var attachments = VkPipelineColorBlendAttachmentState.calloc(colorCount, stack);
            for (int i = 0; i < colorCount; i++) {
                var a = attachments.get(i);
                a.colorWriteMask(key.colorMask);
                if (key.blend) {
                    a.blendEnable(true)
                            .srcColorBlendFactor(blendFactor(key.srcRGB))
                            .dstColorBlendFactor(blendFactor(key.dstRGB))
                            .colorBlendOp(blendOp(key.eqRGB))
                            .srcAlphaBlendFactor(blendFactor(key.srcA))
                            .dstAlphaBlendFactor(blendFactor(key.dstA))
                            .alphaBlendOp(blendOp(key.eqA));
                }
            }
            var colorBlend = VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default().pAttachments(attachments);
            var dynamic = VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default()
                    .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
            var formats = stack.mallocInt(colorCount);
            for (int i = 0; i < colorCount; i++) formats.put(i, key.colorFormats.get(i));
            var rendering = VkPipelineRenderingCreateInfo.calloc(stack).sType$Default()
                    .colorAttachmentCount(colorCount)
                    .pColorAttachmentFormats(formats)
                    .depthAttachmentFormat(key.depthFormat)
                    .stencilAttachmentFormat(key.stencilFormat);
            var ci = VkGraphicsPipelineCreateInfo.calloc(1, stack).sType$Default()
                    .pNext(rendering.address())
                    .pStages(stages)
                    .pVertexInputState(vertexInput)
                    .pInputAssemblyState(inputAssembly)
                    .pViewportState(viewportState)
                    .pRasterizationState(raster)
                    .pMultisampleState(multisample)
                    .pDepthStencilState(depthStencil)
                    .pColorBlendState(colorBlend)
                    .pDynamicState(dynamic)
                    .layout(program.pipelineLayout);
            LongBuffer p = stack.callocLong(1);
            VkCtx.check(vkCreateGraphicsPipelines(VkCtx.vk, 0, ci, null, p), "vkCreateGraphicsPipelines");
            program.graphicsPipelines.put(key, p.get(0));
            return p.get(0);
        }
    }

    //==================== Descriptors
    private static VkCtx.BufferAlloc dummyBuffer;
    private static Tex dummyTexture;

    private static VkCtx.BufferAlloc constantOne;

    //A buffer holding the uint 1, used as the count of single indirect draws
    static long constantOneBuffer() {
        if (constantOne == null) {
            constantOne = VkCtx.createBuffer(16, VkCtx.ALL_BUFFER_USAGE, 1);
            MemoryUtil.memPutInt(constantOne.mapped(), 1);
        }
        return constantOne.buffer();
    }

    private static long dummyBuffer() {
        if (dummyBuffer == null) {
            dummyBuffer = VkCtx.createBuffer(256, VkCtx.ALL_BUFFER_USAGE, 0);
        }
        return dummyBuffer.buffer();
    }

    private static Tex dummyTexture() {
        if (dummyTexture == null) {
            dummyTexture = new Tex(0);
            VkObjects.allocateImage(dummyTexture, GL_RGBA8, 1, 1, 1);
        }
        return dummyTexture;
    }

    private static long maxUboRange = -1, maxSsboRange = -1;
    static int maxPushConstants, uboOffsetAlign;

    static void limits() {
        if (maxUboRange < 0) {
            try (var stack = MemoryStack.stackPush()) {
                var props = VkPhysicalDeviceProperties.calloc(stack);
                vkGetPhysicalDeviceProperties(VkCtx.vk.getPhysicalDevice(), props);
                maxUboRange = Integer.toUnsignedLong(props.limits().maxUniformBufferRange());
                maxSsboRange = Integer.toUnsignedLong(props.limits().maxStorageBufferRange());
                maxPushConstants = props.limits().maxPushConstantsSize();
                uboOffsetAlign = (int) props.limits().minUniformBufferOffsetAlignment();
            }
        }
    }

    static void bindResources(VkCommandBuffer cb, int bindPoint, Program program) {
        limits();
        try (var stack = MemoryStack.stackPush()) {
            if (program.bindings.length != 0) {
                var writes = VkWriteDescriptorSet.calloc(program.bindings.length, stack);
                for (int i = 0; i < program.bindings.length; i++) {
                    var b = program.bindings[i];
                    var w = writes.get(i).sType$Default()
                            .dstBinding(b.binding())
                            .descriptorType(b.descriptorType())
                            .descriptorCount(1);
                    switch (b.descriptorType()) {
                        case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER -> {
                            if (program.pushLayout != null && program.pushLayout.ubo() && b.binding() == VkShaders.LOOSE_UBO_BINDING
                                    && b.descriptorType() == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER) {
                                //Loose uniforms that did not fit in push constants, snapshot them for this command
                                int size = program.pushLayout.size();
                                var st = VkCtx.staging(size, Math.max(16, uboOffsetAlign));
                                MemoryUtil.memCopy(MemoryUtil.memAddress(program.pushData), st.ptr(), size);
                                w.pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(st.buffer()).offset(st.offset()).range(size));
                                continue;
                            }
                            boolean ubo = b.descriptorType() == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                            int unit = b.binding() - (ubo ? VkShaders.UBO_BASE : VkShaders.SSBO_BASE);
                            int name = ubo ? uboBuf[unit] : ssboBuf[unit];
                            long off = ubo ? uboOff[unit] : ssboOff[unit];
                            long size = ubo ? uboSize[unit] : ssboSize[unit];
                            var info = VkDescriptorBufferInfo.calloc(1, stack);
                            var buf = name == 0 ? null : VkObjects.BUFFERS.get(name);
                            if (buf == null || buf.alloc == null) {
                                info.buffer(dummyBuffer()).offset(0).range(VK_WHOLE_SIZE);
                            } else {
                                long range = size == 0 ? buf.size - off : size;
                                range = Math.min(range, ubo ? maxUboRange : maxSsboRange);
                                info.buffer(buf.vk()).offset(off).range(range);
                            }
                            w.pBufferInfo(info);
                        }
                        case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE -> {
                            int unit = b.binding() - VkShaders.TEXTURE_BASE;
                            int texName = unit < MAX_TEX ? texUnit[unit] : 0;
                            Tex tex = texName == 0 ? null : VkObjects.TEXTURES.get(texName);
                            if (tex == null || !tex.allocated()) tex = dummyTexture();
                            long sampler;
                            int samplerName = unit < MAX_TEX ? samplerUnit[unit] : 0;
                            if (samplerName != 0 && VkObjects.SAMPLERS.containsKey(samplerName)) {
                                sampler = VkObjects.SAMPLERS.get(samplerName).state.vk();
                            } else {
                                sampler = tex.samplerState.vk();
                            }
                            var info = VkDescriptorImageInfo.calloc(1, stack)
                                    .imageView(tex.sampleView())
                                    .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                                    .sampler(sampler);
                            w.pImageInfo(info);
                        }
                        case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE -> {
                            int unit = b.binding() - VkShaders.IMAGE_BASE;
                            var tex = VkObjects.tex(imgTex[unit]);
                            int format = imgFormat[unit] == 0 ? 0 : VkObjects.format(imgFormat[unit]).vkFormat();
                            var info = VkDescriptorImageInfo.calloc(1, stack)
                                    .imageView(tex.view(imgLevel[unit], 1, VK_IMAGE_ASPECT_COLOR_BIT, format))
                                    .imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                            w.pImageInfo(info);
                        }
                        default -> throw new IllegalStateException("Unsupported descriptor type " + b.descriptorType());
                    }
                }
                KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cb, bindPoint, program.pipelineLayout, 0, writes);
            }
            if (program.pushSize > 0 && !program.pushLayout.ubo()) {
                vkCmdPushConstants(cb, program.pipelineLayout, program.stageMask, 0,
                        MemoryUtil.memSlice(program.pushData, 0, program.pushSize));
            }
        }
    }
}
