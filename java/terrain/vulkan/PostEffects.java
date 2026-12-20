package terrain.vulkan;

import java.io.IOException;
import java.io.InputStream;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL20;

/**
 * Adapt the GLSL 1.20 interface used by Minecraft's screen effects at runtime.
 * Forge still handles resource-pack selection, shader groups and animations.
 * Neither source strings nor compiled game shaders are stored on disk.
 */
final class PostEffects {
    private static final Set<Integer> programs = new HashSet<>();
    private static final Pattern VARIABLE = Pattern.compile(
            "(?m)^\\h*(uniform|varying|attribute)\\h+(\\w+)\\h+(\\w+)\\h*(?:=[^;]*)?;");
    private static boolean ready;
    private final Map<String, Integer> varying = new HashMap<>();
    private final Map<String, Integer> uniforms = new LinkedHashMap<>();
    private final Map<String, Integer> samplers = new LinkedHashMap<>();
    private final int[] locations = new int[26], samplerLoc = {-1, -1};
    private int words;

    PostEffects() {
        Arrays.fill(locations, -1);
    }

    private static void initialize() {
        if (ready) return;
        try (InputStream in = PostEffects.class.getResourceAsStream("/natives/linux-x86_64/libshaderc.so")) {
            if (in == null) throw new IllegalStateException("Missing shader compiler");
            Path library = Files.createTempFile("native-terrain-shaderc-", ".so");
            try {
                Files.copy(in, library, StandardCopyOption.REPLACE_EXISTING);
                Vulkan.compiler(library.toAbsolutePath().toString());
                ready = true;
            } finally {
                Files.deleteIfExists(library);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load shader compiler", e);
        }
    }

    static void use(int id) {
        if (id != 0 && !programs.contains(id)) {
            initialize();
            new PostEffects().compile(id);
            programs.add(id);
        }
        Vulkan.program(id);
    }

    static void delete(int id) {
        if (programs.remove(id)) Vulkan.releaseProgram(id);
    }

    private void compile(int id) {
        IntBuffer stages = BufferUtils.createIntBuffer(2);
        GL20.glGetAttachedShaders(id, null, stages);
        String vertex = null, fragment = null;
        for (int i = 0; i < 2; ++i) {
            int stage = stages.get(i);
            if (stage == 0) throw new IllegalArgumentException("Missing OpenGL program stage");
            int length = GL20.glGetShaderi(stage, GL20.GL_SHADER_SOURCE_LENGTH);
            if (length < 1 || length > 262144) throw new IllegalArgumentException("Unexpected shader length");
            String text = GL20.glGetShaderSource(stage, length);
            if (GL20.glGetShaderi(stage, GL20.GL_SHADER_TYPE) == GL20.GL_VERTEX_SHADER) vertex = text;
            else fragment = text;
        }
        if (vertex == null || fragment == null) throw new IllegalArgumentException("Expected a screen effect");
        String v = translate(vertex, true);
        String f = translate(fragment, false);
        for (Map.Entry<String, Integer> uniform : uniforms.entrySet())
            locations[uniform.getValue()] = GL20.glGetUniformLocation(id, uniform.getKey());
        for (Map.Entry<String, Integer> sampler : samplers.entrySet())
            samplerLoc[sampler.getValue()] = GL20.glGetUniformLocation(id, sampler.getKey());
        Vulkan.compile(id, v, f, locations, samplerLoc);
    }

    String translate(String source, boolean vertex) {
        String input = source.replaceAll("(?m)^\\h*#(?:version|extension)\\b.*$", "")
                .replaceAll("\\bsample\\b", "ntSample").replaceAll("\\btexture2D\\b", "texture").replaceAll("\\btexture2DLodOffset\\b", "textureLodOffset");
        StringBuffer out = new StringBuffer("#version 450\n"
                + "layout(std140,set=0,binding=0) uniform NtEffect { vec4 ntValues[26]; };\n");
        if (!vertex) out.append("layout(location=0) out vec4 ntOutput;\n");
        Matcher vars = VARIABLE.matcher(input);
        while (vars.find()) {
            String kind = vars.group(1), type = vars.group(2), name = vars.group(3);
            String replacement;
            if (kind.equals("attribute")) {
                if (!name.equals("Position")) throw new IllegalArgumentException("Unsupported attribute " + name);
                replacement = "layout(location=0) in " + type + " Position;";
            } else if (kind.equals("varying")) {
                int loc = varying.computeIfAbsent(name, ignored -> varying.size());
                replacement = "layout(location=" + loc + ") " + (vertex ? "out " : "in ") + type + " " + name + ";";
            } else if (type.equals("sampler2D")) {
                int loc = samplers.computeIfAbsent(name, ignored -> samplers.size());
                if (loc >= samplerLoc.length) throw new IllegalArgumentException("Too many effect samplers");
                replacement = "layout(set=" + (loc+1) + ",binding=0) uniform sampler2D " + name + ";";
            } else {
                Integer loc = uniforms.get(name);
                if (loc == null) {
                    loc = words;
                    uniforms.put(name, loc);
                    words += type.equals("mat4") ? 4 : 1;
                }
                if (words > locations.length) throw new IllegalArgumentException("Too many effect uniforms");
                String expr;
                if ("mat4".equals(type)) {
                    expr = "mat4(ntValues[" + loc + "],ntValues[" + (loc+1) + "],ntValues[" + (loc+2)
                            + "],ntValues[" + (loc+3) + "])";
                } else {
                    String channels = type.equals("float") ? "x" : type.equals("vec2") ? "xy"
                            : type.equals("vec3") ? "xyz" : type.equals("vec4") ? "xyzw" : null;
                    if (channels == null) throw new IllegalArgumentException("Unknown uniform " + type);
                    expr = "ntValues[" + loc + "]." + channels;
                }
                replacement = "\n#define " + name + " (" + expr + ")\n";
            }
            vars.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        vars.appendTail(out);
        if (!vertex) return out.toString().replace("gl_FragColor", "ntOutput");
        return out.toString().replaceFirst("\\bvoid\\s+main\\s*\\(", "void ntOriginal(")
                + "\nvoid main(){ntOriginal();gl_Position.y=-gl_Position.y;"
                + "gl_Position.z=0.5*(gl_Position.z+gl_Position.w);}\n";
    }
}
