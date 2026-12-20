#version 460

layout(location=0) in vec3 position;
layout(location=1) in vec4 color;
layout(location=2) in vec2 uv;
layout(location=3) in ivec2 light;
layout(location=4) in vec4 normal;

struct PassGlobals {
    mat4 projection;
    mat4 lightMatrix;
    vec4 fogColor;
    vec4 fog;
};

struct InstanceData {
    mat4 model;
    vec4 color;
    vec4 tint;
    uvec4 meta;
    vec4 params;
};

struct LightSet {
    vec4 light0;
    vec4 light1;
    vec4 ambient;
    vec4 pad;
};

layout(std430, set=0, binding=0) readonly buffer PassBuffer {
    PassGlobals passes[];
};

layout(std430, set=0, binding=1) readonly buffer InstanceBuffer {
    InstanceData instances[];
};

layout(std430, set=0, binding=2) readonly buffer PassExtras {
    LightSet lights[2048];
    mat4 texMatrices[2048];
} extras;

layout(location=0) out vec4 outTint;
layout(location=1) out vec3 outBaseUV;
layout(location=2) out vec2 outLightUV;
layout(location=3) out float outFogDepth;
layout(location=4) flat out uint outSlot;

const uint INST_TEX0        = 1u << 0;
const uint INST_LIGHTMAP    = 1u << 1;
const uint INST_VLIGHT      = 1u << 2;
const uint INST_VNORMAL     = 1u << 3;
const uint INST_LIGHTING    = 1u << 4;
const uint INST_HURT_TINT   = 1u << 5;
const uint INST_VCOLOR      = 1u << 6;
const uint INST_LABEL_PLATE = 1u << 7;
const uint INST_TEX_MATRIX  = 1u << 8;

void main() {
    uint slot = uint(gl_InstanceIndex) + uint(gl_DrawID);
    InstanceData inst = instances[slot];
    uint flags = inst.meta.x & 0xFFFFu;
    uint passIdx = inst.meta.y & 0xFFFFu;
    PassGlobals pg = passes[passIdx];

    vec4 view = inst.model * vec4(position, 1.0);
    vec4 clip = pg.projection * view;
    gl_Position = vec4(clip.x, -clip.y, 0.5 * (clip.z + clip.w), clip.w);
    gl_PointSize = 1.0;

    vec4 c = (flags & INST_VCOLOR) != 0u ? color : inst.color;
    if ((flags & INST_LIGHTING) != 0u) {
        vec3 n;
        if ((flags & INST_VNORMAL) != 0u) {
            n = normal.xyz;
        } else {
            vec2 nxy = unpackSnorm2x16(inst.meta.w);
            float nz = unpackSnorm2x16(inst.meta.z).y;
            n = vec3(nxy, nz);
        }
        n = normalize(transpose(inverse(mat3(inst.model))) * n);
        uint lightIdx = inst.meta.y >> 16;
        LightSet ls = extras.lights[lightIdx];
        vec3 amount = ls.ambient.rgb;
        amount += ls.light0.w * max(dot(n, ls.light0.xyz), 0.0);
        amount += ls.light1.w * max(dot(n, ls.light1.xyz), 0.0);
        c.rgb = clamp(c.rgb * amount, 0.0, 1.0);
    }
    outTint = c;

    if ((flags & INST_TEX_MATRIX) != 0u) {
        uint texMatIdx = inst.meta.z & 0xFFFFu;
        outBaseUV = (extras.texMatrices[texMatIdx] * vec4(uv, 0.0, 1.0)).xyw;
    } else {
        outBaseUV = vec3(uv, 1.0);
    }
    if ((flags & INST_LABEL_PLATE) != 0u) {
        outBaseUV.z = normal.w > 0.5 ? 0.0 : 1.0;
    }

    vec4 lm = (flags & INST_VLIGHT) != 0u ? vec4(light, 0.0, 1.0) : vec4(inst.params.xy, 0.0, 1.0);
    outLightUV = (pg.lightMatrix * lm).xy;
    outFogDepth = pg.fog.w > 0.5 ? length(view.xyz) : abs(view.z);
    outSlot = slot;
}
