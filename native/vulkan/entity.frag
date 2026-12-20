#version 460
#extension GL_EXT_nonuniform_qualifier : require

layout(constant_id=0) const int fogMode = 0;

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

layout(std430, set=0, binding=0) readonly buffer PassBuffer {
    PassGlobals passes[];
};

layout(std430, set=0, binding=1) readonly buffer InstanceBuffer {
    InstanceData instances[];
};

layout(set=2, binding=0) uniform sampler2D lightmap;
#ifdef FIXED_MATERIALS
layout(set=3, binding=0) uniform sampler2D materials[FIXED_MATERIALS];
#else
layout(set=3, binding=0) uniform sampler2D materials[];
#endif

layout(location=0) in vec4 inTint;
layout(location=1) in vec3 inBaseUV;
layout(location=2) in vec2 inLightUV;
layout(location=3) in float inFogDepth;
layout(location=4) flat in uint inSlot;
layout(location=0) out vec4 outputColor;

const uint INST_TEX0        = 1u << 0;
const uint INST_LIGHTMAP    = 1u << 1;
const uint INST_HURT_TINT   = 1u << 5;
const uint INST_LABEL_PLATE = 1u << 7;
const uint INST_ALPHA_TEST  = 1u << 9;

bool rejected(float a, uint func, float ref) {
    switch (func) {
        case 0u: return true;        // GL_NEVER (512)
        case 1u: return a >= ref;    // GL_LESS (513)
        case 2u: return a != ref;    // GL_EQUAL (514)
        case 3u: return a > ref;     // GL_LEQUAL (515)
        case 4u: return a <= ref;    // GL_GREATER (516)
        case 5u: return a == ref;    // GL_NOTEQUAL (517)
        case 6u: return a < ref;     // GL_GEQUAL (518)
        default: return false;       // GL_ALWAYS (519)
    }
}

void main() {
    InstanceData inst = instances[inSlot];
    uint flags = inst.meta.x & 0xFFFFu;
    vec4 c = inTint;
    if ((flags & INST_TEX0) != 0u) {
        if ((flags & INST_LABEL_PLATE) == 0u || inBaseUV.z >= 0.5) {
            uint matId = inst.meta.x >> 16;
            c *= texture(materials[nonuniformEXT(matId)], inBaseUV.xy);
        }
    }
    if ((flags & INST_ALPHA_TEST) != 0u) {
        uint alphaFunc = (flags >> 10) & 7u;
        if (rejected(c.a, alphaFunc, inst.params.z)) discard;
    }
    if ((flags & INST_HURT_TINT) != 0u) {
        c.rgb = mix(c.rgb, inst.tint.rgb, inst.tint.a);
    }
    if ((flags & INST_LIGHTMAP) != 0u) {
        c.rgb *= textureLod(lightmap, inLightUV, 0.0).rgb;
    }
    if (fogMode != 0) {
        uint passIdx = inst.meta.y & 0xFFFFu;
        PassGlobals pg = passes[passIdx];
        float dist = inFogDepth * pg.fog.z;
        float factor = fogMode == 9729
            ? (pg.fog.y - inFogDepth) / (pg.fog.y - pg.fog.x)
            : exp(fogMode == 2049 ? -dist * dist : -dist);
        c.rgb = mix(pg.fogColor.rgb, c.rgb, clamp(factor, 0.0, 1.0));
    }
    outputColor = c;
}
