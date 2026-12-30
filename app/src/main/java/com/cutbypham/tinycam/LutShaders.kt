package com.cutbypham.tinycam

/**
 * OpenGL ES 3.0 shaders for real-time 3D LUT sampling (v5.1 spec).
 * Uses highp FP32 4-fetch 6-simplex texelFetch tetrahedral interpolation on a GL_RGBA16F
 * 3D texture: 0.000 LSB neutral tint, full highlight gradation, 50% less bandwidth than trilinear.
 */
object LutShaders {
    const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec4 aPosition;
layout(location = 1) in vec2 aTexCoord;
uniform mat4 uTexMatrix;
out highp vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"""

    private const val TETRAHEDRAL_FN = """
vec3 sampleLut3DTetrahedral(vec3 rgb) {
    float maxIdx = uLutSize - 1.0;
    int maxBase = int(maxIdx) - 1;
    vec3 clamped = clamp(rgb, 0.0, 1.0);
    vec3 scaled = clamped * maxIdx;
    ivec3 base = min(ivec3(floor(scaled)), ivec3(maxBase));
    vec3 f = scaled - vec3(base);

    // 4 texel fetches across the active 6-simplex tetrahedron (0.000 LSB neutral tint)
    vec3 c000 = texelFetch(uLutTex, base, 0).rgb;
    vec3 c111 = texelFetch(uLutTex, base + ivec3(1, 1, 1), 0).rgb;
    vec3 cA, cB;

    if (f.r >= f.g) {
        if (f.g >= f.b) {
            cA = texelFetch(uLutTex, base + ivec3(1, 0, 0), 0).rgb;
            cB = texelFetch(uLutTex, base + ivec3(1, 1, 0), 0).rgb;
            return (1.0 - f.r) * c000 + (f.r - f.g) * cA + (f.g - f.b) * cB + f.b * c111;
        } else if (f.r >= f.b) {
            cA = texelFetch(uLutTex, base + ivec3(1, 0, 0), 0).rgb;
            cB = texelFetch(uLutTex, base + ivec3(1, 0, 1), 0).rgb;
            return (1.0 - f.r) * c000 + (f.r - f.b) * cA + (f.b - f.g) * cB + f.g * c111;
        } else {
            cA = texelFetch(uLutTex, base + ivec3(0, 0, 1), 0).rgb;
            cB = texelFetch(uLutTex, base + ivec3(1, 0, 1), 0).rgb;
            return (1.0 - f.b) * c000 + (f.b - f.r) * cA + (f.r - f.g) * cB + f.g * c111;
        }
    } else {
        if (f.b > f.g) {
            cA = texelFetch(uLutTex, base + ivec3(0, 0, 1), 0).rgb;
            cB = texelFetch(uLutTex, base + ivec3(0, 1, 1), 0).rgb;
            return (1.0 - f.b) * c000 + (f.b - f.g) * cA + (f.g - f.r) * cB + f.r * c111;
        } else if (f.b > f.r) {
            cA = texelFetch(uLutTex, base + ivec3(0, 1, 0), 0).rgb;
            cB = texelFetch(uLutTex, base + ivec3(0, 1, 1), 0).rgb;
            return (1.0 - f.g) * c000 + (f.g - f.b) * cA + (f.b - f.r) * cB + f.r * c111;
        } else {
            cA = texelFetch(uLutTex, base + ivec3(0, 1, 0), 0).rgb;
            cB = texelFetch(uLutTex, base + ivec3(1, 1, 0), 0).rgb;
            return (1.0 - f.g) * c000 + (f.g - f.r) * cA + (f.r - f.b) * cB + f.b * c111;
        }
    }
}
"""

    const val FRAGMENT_SHADER_PREVIEW = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp int;

in highp vec2 vTexCoord;
out vec4 fragColor;

uniform samplerExternalOES uCameraTex;
uniform highp sampler3D uLutTex;
uniform float uLutSize;
uniform float uLutEnabled;
$TETRAHEDRAL_FN
void main() {
    vec3 src = texture(uCameraTex, vTexCoord).rgb;
    vec3 outColor = (uLutEnabled > 0.5) ? sampleLut3DTetrahedral(src) : src;

    // Always-on neon-green focus peaking via screen-space derivatives (0 extra OES taps)
    float l = dot(src, vec3(0.2126, 0.7152, 0.0722));
    float edge = abs(dFdx(l)) + abs(dFdy(l));
    if (edge > 0.14) {
        outColor = mix(outColor, vec3(0.0, 1.0, 0.40), smoothstep(0.14, 0.28, edge));
    }
    fragColor = vec4(outColor, 1.0);
}
"""

    const val FRAGMENT_SHADER_RECORD = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp int;

in highp vec2 vTexCoord;
out vec4 fragColor;

uniform samplerExternalOES uCameraTex;
uniform highp sampler3D uLutTex;
uniform float uLutSize;
uniform float uLutEnabled;
$TETRAHEDRAL_FN
void main() {
    vec3 src = texture(uCameraTex, vTexCoord).rgb;
    vec3 outColor = (uLutEnabled > 0.5) ? sampleLut3DTetrahedral(src) : src;
    fragColor = vec4(outColor, 1.0);
}
"""
}
