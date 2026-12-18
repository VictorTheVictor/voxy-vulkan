package me.cortex.voxy.client.core.gl.vgl;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.lwjgl.util.shaderc.Shaderc.*;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Translates voxy's OpenGL flavoured GLSL into vulkan SPIR-V.
 *
 * - Loose uniforms with an explicit location are moved into a block packed in location order at link time: push
 *   constants when they fit the device limit, otherwise a uniform buffer at {@link #LOOSE_UBO_BINDING}
 * - Bindings of each resource kind are shifted into their own range of descriptor set 0 (patched in the SPIR-V)
 * - gl_DepthRange is replaced with the constant [0,1] range voxy's viewports use
 * - Varyings without an explicit location are given matching locations by name across the program's stages
 * - gl_VertexID/gl_InstanceID are mapped to their vulkan equivalents
 */
public final class VkShaders {
    private VkShaders() {}

    public static final int UBO_BASE = 0;
    public static final int SSBO_BASE = 16;
    public static final int TEXTURE_BASE = 64;
    public static final int IMAGE_BASE = 96;

    private static long compiler;

    private static synchronized long compiler() {
        if (compiler == 0) {
            compiler = shaderc_compiler_initialize();
            if (compiler == 0) throw new IllegalStateException("Failed to initialize shaderc");
        }
        return compiler;
    }

    private static long makeOptions() {
        long opts = shaderc_compile_options_initialize();
        shaderc_compile_options_set_target_env(opts, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
        shaderc_compile_options_set_target_spirv(opts, shaderc_spirv_version_1_5);
        shaderc_compile_options_set_auto_bind_uniforms(opts, true);
        //NOTE: glslang's GLSL resolver does not apply binding bases to explicit bindings, so the
        // per kind shift is instead applied by patching the SPIR-V in reflect()
        shaderc_compile_options_set_optimization_level(opts, shaderc_optimization_level_zero);
        return opts;
    }

    public static int shadercKind(int glType) {
        return switch (glType) {
            case 0x8B31 -> shaderc_glsl_vertex_shader;//GL_VERTEX_SHADER
            case 0x8B30 -> shaderc_glsl_fragment_shader;//GL_FRAGMENT_SHADER
            case 0x91B9 -> shaderc_glsl_compute_shader;//GL_COMPUTE_SHADER
            case 0x8DD9 -> shaderc_glsl_geometry_shader;
            default -> throw new IllegalArgumentException("Unsupported shader type " + glType);
        };
    }

    public static int vkStage(int glType) {
        return switch (glType) {
            case 0x8B31 -> VK_SHADER_STAGE_VERTEX_BIT;
            case 0x8B30 -> VK_SHADER_STAGE_FRAGMENT_BIT;
            case 0x91B9 -> VK_SHADER_STAGE_COMPUTE_BIT;
            case 0x8DD9 -> VK_SHADER_STAGE_GEOMETRY_BIT;
            default -> throw new IllegalArgumentException("Unsupported shader type " + glType);
        };
    }

    public static final class CompileException extends RuntimeException {
        public CompileException(String msg) {
            super(msg);
        }
    }

    public static String preprocess(int glType, String source, String name) {
        long opts = makeOptions();
        try {
            long res = shaderc_compile_into_preprocessed_text(compiler(), source, shadercKind(glType), name, "main", opts);
            try {
                if (shaderc_result_get_compilation_status(res) != shaderc_compilation_status_success) {
                    throw new CompileException(shaderc_result_get_error_message(res));
                }
                ByteBuffer bytes = shaderc_result_get_bytes(res);
                return MemoryUtil.memUTF8(bytes, bytes.remaining());
            } finally {
                shaderc_result_release(res);
            }
        } finally {
            shaderc_compile_options_release(opts);
        }
    }

    public static ByteBuffer compile(int glType, String source, String name) {
        long opts = makeOptions();
        try {
            long res = shaderc_compile_into_spv(compiler(), source, shadercKind(glType), name, "main", opts);
            try {
                if (shaderc_result_get_compilation_status(res) != shaderc_compilation_status_success) {
                    throw new CompileException(shaderc_result_get_error_message(res));
                }
                ByteBuffer bytes = shaderc_result_get_bytes(res);
                ByteBuffer copy = ByteBuffer.allocateDirect(bytes.remaining()).order(ByteOrder.nativeOrder());
                copy.put(bytes).flip();
                return copy;
            } finally {
                shaderc_result_release(res);
            }
        } finally {
            shaderc_compile_options_release(opts);
        }
    }

    //==================== Source translation

    public record PushUniform(int location, String type, String name) {}

    public static final String PUSH_PLACEHOLDER = "\n/*VOXY_PUSH_CONSTANTS*/\n";

    /**
     * Push constant layout of a program: GL shaders may (and voxy's do) use overlapping uniform locations
     * for matrices, so offsets are packed by location order rather than derived from the location
     */
    //GL uniform buffer unit reserved for loose uniforms that do not fit in the device's push constants
    public static final int LOOSE_UBO_BINDING = UBO_BASE + 15;

    public record PushLayout(String block, int[] offsetOfLocation, int size, boolean ubo) {
        public int offset(int location) {
            return location < this.offsetOfLocation.length ? this.offsetOfLocation[location] : -1;
        }
    }

    public static int pushSize(String type) {
        return switch (type) {
            case "mat4" -> 64;
            case "mat3" -> 48;
            case "mat2" -> 32;
            case "vec4", "ivec4", "uvec4", "dvec2", "u64vec2", "i64vec2" -> 16;
            case "vec3", "ivec3", "uvec3" -> 12;
            case "vec2", "ivec2", "uvec2", "double", "uint64_t", "int64_t" -> 8;
            case "float", "int", "uint", "bool" -> 4;
            default -> throw new CompileException("Unsupported loose uniform type " + type);
        };
    }

    private static int pushAlign(String type) {
        return switch (type) {
            case "vec2", "ivec2", "uvec2", "double", "uint64_t", "int64_t" -> 8;
            case "float", "int", "uint", "bool" -> 4;
            default -> 16;
        };
    }

    public static PushLayout pushLayout(List<StageSource> stages, int maxPushSize) {
        Map<Integer, PushUniform> byLocation = new TreeMap<>();
        for (var stage : stages) {
            for (var u : stage.pushUniforms) {
                var prev = byLocation.putIfAbsent(u.location(), u);
                if (prev != null && !(prev.type().equals(u.type()) && prev.name().equals(u.name()))) {
                    throw new CompileException("Conflicting uniforms at location " + u.location() + ": " + prev + " vs " + u);
                }
            }
        }
        if (byLocation.isEmpty()) return new PushLayout("", new int[0], 0, false);
        int maxLoc = ((TreeMap<Integer, PushUniform>) byLocation).lastKey();
        int[] offsets = new int[maxLoc + 1];
        Arrays.fill(offsets, -1);
        StringBuilder block = new StringBuilder();
        int offset = 0;
        for (var u : byLocation.values()) {
            int align = pushAlign(u.type());
            offset = (offset + align - 1) & -align;
            offsets[u.location()] = offset;
            block.append("    layout(offset=").append(offset).append(") ").append(u.type()).append(' ').append(u.name()).append(";\n");
            offset += pushSize(u.type());
        }
        block.append("};\n");
        //Offsets follow std140 rules for every supported type, so the same layout works as a uniform buffer
        boolean ubo = offset > maxPushSize;
        block.insert(0, ubo ? "layout(std140, binding=" + LOOSE_UBO_BINDING + ") uniform VoxyLooseUniforms {\n" : "layout(push_constant) uniform VoxyPushConstants {\n");
        return new PushLayout(block.toString(), offsets, offset, ubo);
    }

    private static final Pattern LOOSE_UNIFORM = Pattern.compile(
            "layout\\s*\\(\\s*location\\s*=\\s*(\\d+)\\s*\\)\\s*uniform\\s+(\\w+)\\s+(\\w+)\\s*;");

    private static final Pattern VARYING = Pattern.compile(
            "(?m)^[ \\t]*(layout\\s*\\(([^)]*)\\)\\s*)?((?:(?:flat|smooth|noperspective|centroid|invariant|precise|highp|mediump|lowp)\\s+)*)(in|out)\\s+((?:(?:flat|smooth|noperspective|centroid)\\s+)*)(\\w+)\\s+(\\w+)\\s*(\\[\\s*(\\d+)\\s*\\])?\\s*;");

    private static final Pattern VERSION_LINE = Pattern.compile("(?m)^\\s*#version[^\\n]*\\n");

    /**
     * Per stage translation state, created from the preprocessed source
     */
    public static final class StageSource {
        public final int glType;
        public String source;
        public final List<PushUniform> pushUniforms = new ArrayList<>();

        StageSource(int glType, String source) {
            this.glType = glType;
            this.source = source;
        }
    }

    /**
     * First translation pass, done per shader object
     */
    public static StageSource translateStage(int glType, String source, String name) {
        String pre = preprocess(glType, source, name);
        var stage = new StageSource(glType, pre);

        //Move loose uniforms into a push constant block
        Matcher m = LOOSE_UNIFORM.matcher(pre);
        StringBuilder sb = new StringBuilder();
        int insertAt = -1;
        while (m.find()) {
            stage.pushUniforms.add(new PushUniform(Integer.parseInt(m.group(1)), m.group(2), m.group(3)));
            m.appendReplacement(sb, "");
            if (insertAt == -1) {
                insertAt = sb.length();
            }
        }
        m.appendTail(sb);
        if (!stage.pushUniforms.isEmpty()) {
            //The block itself is generated at link time, once the uniforms of every stage are known
            sb.insert(insertAt, PUSH_PLACEHOLDER);
        }
        String src = sb.toString();

        //Viewports are always created with a depth range of [0,1]
        src = src.replaceAll("\\bgl_DepthRange\\s*\\.\\s*near\\b", "0.0");
        src = src.replaceAll("\\bgl_DepthRange\\s*\\.\\s*far\\b", "1.0");
        src = src.replaceAll("\\bgl_DepthRange\\s*\\.\\s*diff\\b", "1.0");
        src = src.replaceAll("\\bgl_VertexID\\b", "gl_VertexIndex");
        src = src.replaceAll("\\bgl_InstanceID\\b", "(gl_InstanceIndex-gl_BaseInstance)");
        if (src.contains("gl_BaseInstance") || src.contains("gl_DrawID") || src.contains("gl_BaseVertex")) {
            if (!src.contains("GL_ARB_shader_draw_parameters")) {
                src = VERSION_LINE.matcher(src).replaceFirst(mr -> Matcher.quoteReplacement(mr.group() + "#extension GL_ARB_shader_draw_parameters : enable\n"));
            }
        }
        stage.source = src;
        return stage;
    }

    private static int locationCount(String type, String arrayLen) {
        int base = switch (type) {
            case "mat4", "dmat2", "dmat3", "dmat4", "mat4x3", "mat4x2" -> 4;
            case "mat3", "mat3x4", "mat3x2" -> 3;
            case "mat2", "mat2x3", "mat2x4" -> 2;
            default -> 1;
        };
        return base * (arrayLen == null ? 1 : Integer.parseInt(arrayLen));
    }

    private static int explicitLocation(String layout) {
        if (layout == null) return -1;
        var m = Pattern.compile("location\\s*=\\s*(\\d+)").matcher(layout);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /**
     * Second translation pass done at link time, assigns locations to varyings that have none so that they match by name
     */
    public static void assignVaryingLocations(List<StageSource> stages) {
        //Find all explicit locations and the varyings needing one
        int maxExplicit = -1;
        Map<String, Integer> sizes = new LinkedHashMap<>();
        for (var stage : stages) {
            if (stage.glType == 0x91B9) continue;
            Matcher m = VARYING.matcher(stage.source);
            while (m.find()) {
                boolean isIn = m.group(4).equals("in");
                if (stage.glType == 0x8B31 && isIn) continue;//vertex attributes
                if (stage.glType == 0x8B30 && !isIn) continue;//fragment outputs handled separately
                int loc = explicitLocation(m.group(2));
                int count = locationCount(m.group(6), m.group(9));
                if (loc >= 0) {
                    maxExplicit = Math.max(maxExplicit, loc + count - 1);
                } else {
                    sizes.merge(m.group(7), count, Math::max);
                }
            }
        }
        Map<String, Integer> assigned = new HashMap<>();
        int next = maxExplicit + 1;
        for (var e : sizes.entrySet()) {
            assigned.put(e.getKey(), next);
            next += e.getValue();
        }

        for (var stage : stages) {
            if (stage.glType == 0x91B9) continue;
            Matcher m = VARYING.matcher(stage.source);
            StringBuilder sb = new StringBuilder();
            int fragOut = 0;
            while (m.find()) {
                boolean isIn = m.group(4).equals("in");
                String replacement = null;
                if (explicitLocation(m.group(2)) < 0) {
                    Integer loc = null;
                    if (stage.glType == 0x8B30 && !isIn) {
                        loc = fragOut++;
                    } else if (!(stage.glType == 0x8B31 && isIn)) {
                        loc = assigned.get(m.group(7));
                    }
                    if (loc != null) {
                        String layoutInner = m.group(2) == null ? "" : m.group(2).trim();
                        String layout = "layout(" + (layoutInner.isEmpty() ? "" : layoutInner + ", ") + "location=" + loc + ") ";
                        replacement = layout + m.group(3) + m.group(4) + " " + m.group(5) + m.group(6) + " " + m.group(7) + (m.group(8) == null ? "" : m.group(8)) + ";";
                    }
                }
                m.appendReplacement(sb, Matcher.quoteReplacement(replacement == null ? m.group() : replacement));
            }
            m.appendTail(sb);
            stage.source = sb.toString();
        }
    }

    //==================== SPIR-V reflection

    public record Binding(int binding, int descriptorType) {}

    /**
     * Returns the descriptor bindings statically used by the entry point of the module
     */
    /**
     * Reflects the descriptors used by the module, and shifts every binding into the range of its
     * resource kind (GL has a separate binding namespace per kind), patching the SPIR-V in place
     */
    public static List<Binding> reflect(ByteBuffer spirv) {
        IntBuffer words = spirv.duplicate().order(ByteOrder.nativeOrder()).asIntBuffer();
        int n = words.remaining();
        if (n < 5 || words.get(0) != 0x07230203) {
            throw new IllegalStateException("Invalid SPIR-V");
        }
        Map<Integer, Integer> bindingOf = new HashMap<>();
        Map<Integer, Integer> bindingWord = new HashMap<>();
        Set<Integer> blockTypes = new HashSet<>();
        Set<Integer> bufferBlockTypes = new HashSet<>();
        Map<Integer, int[]> pointers = new HashMap<>();//id -> {storageClass, pointee}
        Map<Integer, Integer> imageSampled = new HashMap<>();//image type id -> sampled value
        Set<Integer> sampledImageTypes = new HashSet<>();
        Map<Integer, Integer> arrayElem = new HashMap<>();
        Map<Integer, int[]> variables = new LinkedHashMap<>();//id -> {pointerType, storageClass}
        Set<Integer> interfaceIds = new HashSet<>();

        int i = 5;
        while (i < n) {
            int w = words.get(i);
            int op = w & 0xFFFF;
            int wc = w >>> 16;
            if (wc == 0) break;
            switch (op) {
                case 15 -> {//OpEntryPoint: model, id, name..., interface...
                    int j = i + 3;
                    //skip the literal string
                    while (j < i + wc) {
                        int word = words.get(j++);
                        if ((word >>> 24) == 0 || ((word >>> 16) & 0xFF) == 0 || ((word >>> 8) & 0xFF) == 0 || (word & 0xFF) == 0) break;
                    }
                    for (; j < i + wc; j++) interfaceIds.add(words.get(j));
                }
                case 71 -> {//OpDecorate
                    int target = words.get(i + 1);
                    int deco = words.get(i + 2);
                    if (deco == 33) {
                        bindingOf.put(target, words.get(i + 3));
                        bindingWord.put(target, i + 3);
                    }
                    else if (deco == 2) blockTypes.add(target);
                    else if (deco == 3) bufferBlockTypes.add(target);
                }
                case 25 -> imageSampled.put(words.get(i + 1), words.get(i + 7));//OpTypeImage
                case 27 -> sampledImageTypes.add(words.get(i + 1));//OpTypeSampledImage
                case 28, 29 -> arrayElem.put(words.get(i + 1), words.get(i + 2));//OpTypeArray / RuntimeArray
                case 32 -> pointers.put(words.get(i + 1), new int[]{words.get(i + 2), words.get(i + 3)});//OpTypePointer
                case 59 -> variables.put(words.get(i + 2), new int[]{words.get(i + 1), words.get(i + 3)});//OpVariable
                default -> {}
            }
            i += wc;
        }

        List<Binding> out = new ArrayList<>();
        for (var e : variables.entrySet()) {
            int id = e.getKey();
            if (!bindingOf.containsKey(id)) continue;
            int storage = e.getValue()[1];
            int[] ptr = pointers.get(e.getValue()[0]);
            if (ptr == null) continue;
            int type = ptr[1];
            while (arrayElem.containsKey(type)) type = arrayElem.get(type);
            int descType;
            if (storage == 12) {
                descType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
            } else if (storage == 2) {
                descType = bufferBlockTypes.contains(type) ? VK_DESCRIPTOR_TYPE_STORAGE_BUFFER : VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
            } else if (storage == 0) {
                if (sampledImageTypes.contains(type)) {
                    descType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                } else if (imageSampled.containsKey(type)) {
                    descType = imageSampled.get(type) == 2 ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE;
                } else {
                    continue;
                }
            } else {
                continue;
            }
            int base = switch (descType) {
                case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER -> UBO_BASE;
                case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER -> SSBO_BASE;
                case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE -> IMAGE_BASE;
                default -> TEXTURE_BASE;
            };
            int binding = bindingOf.get(id) + base;
            words.put(bindingWord.get(id), binding);
            if (!interfaceIds.contains(id)) continue;//Not statically used
            out.add(new Binding(binding, descType));
        }
        return out;
    }
}
