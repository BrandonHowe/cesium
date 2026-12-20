#version 450
layout(constant_id=0) const bool batched = false;
layout(constant_id=1) const int features = 0;
layout(location=1) in vec4 color;
#ifdef PACKED
layout(location=0) in uvec4 indices;
layout(location=2) in uvec2 atlas;
layout(std430, set=0, binding=1) readonly buffer Dictionary { uint bits[]; } dict;
float fetchValue(uint index) { return uintBitsToFloat(dict.bits[index]); }
#else
layout(location=0) in vec3 position;
layout(location=2) in vec2 uv;
layout(location=3) in ivec2 light;
#endif
layout(location=4) in vec4 normal;

struct Part {
    mat4 model;
    vec4 color, light;
};

layout(std140, set=0, binding=0) uniform State {
    mat4 projection, model, tex, lightMatrix;
    vec4 color, fogColor, fog, constantLight;
    vec4 light0, light1, ambient, normal, tint;
    ivec4 flags;
    vec4 texgen[4];
    Part parts[64];
} s;

layout(location=0) out vec4 tint;
layout(location=1) out vec3 baseUV;
layout(location=2) out vec2 lightUV;
layout(location=3) out float fogDepth;
#ifdef MATERIALS
layout(location=4) flat out uint material;
#endif

void main() {
#ifdef PACKED
    vec3 position = vec3(fetchValue(indices.x), fetchValue(indices.y), fetchValue(indices.z));
    vec2 uv = vec2(fetchValue(atlas.x), fetchValue(atlas.y));
    int lightWord = int(dict.bits[indices.w]);
    ivec2 light = ivec2(bitfieldExtract(lightWord, 0, 16), lightWord >> 16);
#endif
    int index = gl_VertexIndex / 24;
    mat4 model = batched ? s.parts[index].model : s.model;
    if ((features & 256) != 0) model[3] = s.parts[gl_InstanceIndex].color;
    vec4 view = model * vec4(position, 1.0);
    vec4 clip = s.projection * view;
    gl_Position = vec4(clip.x, -clip.y, 0.5 * (clip.z + clip.w), clip.w);
    gl_PointSize = 1;
    tint = batched ? s.parts[index].color : (features & 64) != 0 ? color : s.color;
    if ((features & 16) != 0) {
        vec3 n = (features & 8) != 0 ? normal.xyz : s.normal.xyz;
        n = normalize(transpose(inverse(mat3(model))) * n);
        vec3 amount = s.ambient.rgb;
        amount += s.light0.w * max(dot(n, s.light0.xyz), 0.0);
        amount += s.light1.w * max(dot(n, s.light1.xyz), 0.0);
        tint.rgb = clamp(tint.rgb * amount, 0.0, 1.0);
    }
    vec4 coords = vec4(uv, 0.0, 1.0);
    if ((features & 128) != 0) {
        for (int i = 0; i < 4; ++i) {
            if ((s.flags.w & (1 << i)) != 0) {
                vec4 source = (s.flags.w & (16 << i)) != 0 ? view : vec4(position, 1.0);
                coords[i] = dot(s.texgen[i], source);
            }
        }
    }
    baseUV = (s.tex * coords).xyw;
    // The first quad of a combined label uses just its vertex color.
    if ((features & 512) != 0) baseUV.z = gl_VertexIndex < 4 ? 0.0 : 1.0;
    vec4 lm = batched ? s.parts[index].light : (features & 4) != 0 ? vec4(light, 0.0, 1.0) : s.constantLight;
#ifdef MATERIALS
    material = uint(lm.z);
    lm.z = 0.0;
#endif
    lightUV = (s.lightMatrix * lm).xy;
    fogDepth = s.fog.w > 0.5 ? length(view.xyz) : abs(view.z);
}
