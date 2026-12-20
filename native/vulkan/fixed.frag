#version 450
#ifdef MATERIALS
#extension GL_EXT_nonuniform_qualifier : require
layout(location=4) flat in uint material;
layout(set=3, binding=0) uniform sampler2D layers[512];
#define diffuse layers[nonuniformEXT(material)]
#endif
layout(constant_id=1) const int features = 0;
layout(constant_id=2) const int alphaMode = 0;
layout(constant_id=3) const int fogMode = 0;
layout(std140, set=0, binding=0) uniform State {
    mat4 projection, model, tex, lightMatrix;
    vec4 color, fogColor, fog, constantLight;
    vec4 light0, light1, ambient, normal, tint;
    ivec4 flags;
} s;
#ifndef MATERIALS
layout(set=1, binding=0) uniform sampler2D diffuse;
#endif
layout(set=2, binding=0) uniform sampler2D lightmap;

layout(location=0) in vec4 tint;
layout(location=1) in vec3 baseUV;
layout(location=2) in vec2 lightUV;
layout(location=3) in float fogDepth;
layout(location=0) out vec4 outputColor;

bool rejected(float a, int func, float ref) {
    switch(func) {
        case 512: return true;
        case 513: return a >= ref;
        case 514: return a != ref;
        case 515: return a > ref;
        case 516: return a <= ref;
        case 517: return a == ref;
        case 518: return a < ref;
        default: return false;
    }
}

void main() {
    vec4 c = tint;
    if ((features & 1) != 0) {
        vec4 texel = (features & 128) != 0 ? textureProj(diffuse, baseUV) : texture(diffuse, baseUV.xy);
        if ((features & 512) == 0 || baseUV.z >= 0.5) c *= texel;
    }
    // The lightmap and hurt tint affect only RGB. Reject transparent texels
    // before either operation. The lightmap has only a single mip level.
    if (alphaMode != 0 && rejected(c.a, alphaMode, s.normal.w)) discard;
    if ((features & 32) != 0) c.rgb = mix(c.rgb, s.tint.rgb, s.tint.a);
    if ((features & 2) != 0) c.rgb *= textureLod(lightmap, lightUV, 0.0).rgb;
    if (fogMode != 0) {
        float distance = fogDepth * s.fog.z;
        float factor = fogMode == 9729 ? (s.fog.y - fogDepth) / (s.fog.y - s.fog.x)
            : exp(fogMode == 2049 ? -distance * distance : -distance);
        c.rgb = mix(s.fogColor.rgb, c.rgb, clamp(factor, 0.0, 1.0));
    }
    outputColor = c;
}
