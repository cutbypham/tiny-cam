package com.cutbypham.tinycam

/**
 * OpenGL ES 3.0 shaders for real-time tetrahedral 3D LUT sampling.
 * Uses exact half-texel alignment and Red-fastest Adobe Cube Spec 1.0 layout.
 */
object LutShaders {
    const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec4 aPosition;
layout(location = 1) in vec2 aTexCoord;
uniform mat4 uTexMatrix;
out vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"""

    const val FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
precision mediump sampler3D;

in vec2 vTexCoord;
out vec4 fragColor;

uniform samplerExternalOES uCameraTex;
uniform sampler3D uLutTex;
uniform float uLutSize;
uniform float uLutEnabled;
uniform float uPeakingEnabled;
uniform vec2 uTexelSize;

vec3 sampleLutTetrahedral(vec3 color) {
    vec3 c = clamp(color, 0.0, 1.0);
    float maxIdx = uLutSize - 1.0;
    vec3 scaled = c * maxIdx;
    vec3 baseIdx = floor(scaled);
    vec3 f = scaled - baseIdx;

    vec3 p000 = (baseIdx + 0.5) / uLutSize;
    vec3 p111 = (min(baseIdx + 1.0, vec3(maxIdx)) + 0.5) / uLutSize;
    vec3 texStep = vec3(1.0 / uLutSize);

    vec3 c000 = texture(uLutTex, p000).rgb;
    vec3 c111 = texture(uLutTex, p111).rgb;

    if (f.r > f.g) {
        if (f.g > f.b) {
            vec3 c100 = texture(uLutTex, min(p000 + vec3(texStep.x, 0.0, 0.0), p111)).rgb;
            vec3 c110 = texture(uLutTex, min(p000 + vec3(texStep.x, texStep.y, 0.0), p111)).rgb;
            return c000 + f.r * (c100 - c000) + f.g * (c110 - c100) + f.b * (c111 - c110);
        } else if (f.r > f.b) {
            vec3 c100 = texture(uLutTex, min(p000 + vec3(texStep.x, 0.0, 0.0), p111)).rgb;
            vec3 c101 = texture(uLutTex, min(p000 + vec3(texStep.x, 0.0, texStep.z), p111)).rgb;
            return c000 + f.r * (c100 - c000) + f.b * (c101 - c100) + f.g * (c111 - c101);
        } else {
            vec3 c001 = texture(uLutTex, min(p000 + vec3(0.0, 0.0, texStep.z), p111)).rgb;
            vec3 c101 = texture(uLutTex, min(p000 + vec3(texStep.x, 0.0, texStep.z), p111)).rgb;
            return c000 + f.b * (c001 - c000) + f.r * (c101 - c001) + f.g * (c111 - c101);
        }
    } else {
        if (f.b > f.g) {
            vec3 c001 = texture(uLutTex, min(p000 + vec3(0.0, 0.0, texStep.z), p111)).rgb;
            vec3 c011 = texture(uLutTex, min(p000 + vec3(0.0, texStep.y, texStep.z), p111)).rgb;
            return c000 + f.b * (c001 - c000) + f.g * (c011 - c001) + f.r * (c111 - c011);
        } else if (f.b > f.r) {
            vec3 c010 = texture(uLutTex, min(p000 + vec3(0.0, texStep.y, 0.0), p111)).rgb;
            vec3 c011 = texture(uLutTex, min(p000 + vec3(0.0, texStep.y, texStep.z), p111)).rgb;
            return c000 + f.g * (c010 - c000) + f.b * (c011 - c010) + f.r * (c111 - c011);
        } else {
            vec3 c010 = texture(uLutTex, min(p000 + vec3(0.0, texStep.y, 0.0), p111)).rgb;
            vec3 c110 = texture(uLutTex, min(p000 + vec3(texStep.x, texStep.y, 0.0), p111)).rgb;
            return c000 + f.g * (c010 - c000) + f.r * (c110 - c010) + f.b * (c111 - c110);
        }
    }
}

void main() {
    vec4 src = texture(uCameraTex, vTexCoord);
    vec3 outColor = (uLutEnabled > 0.5) ? sampleLutTetrahedral(src.rgb) : src.rgb;
    if (uPeakingEnabled > 0.5) {
        const vec3 luma = vec3(0.2126, 0.7152, 0.0722);
        float lL = dot(texture(uCameraTex, vTexCoord + vec2(-uTexelSize.x, 0.0)).rgb, luma);
        float lR = dot(texture(uCameraTex, vTexCoord + vec2( uTexelSize.x, 0.0)).rgb, luma);
        float lU = dot(texture(uCameraTex, vTexCoord + vec2(0.0, -uTexelSize.y)).rgb, luma);
        float lD = dot(texture(uCameraTex, vTexCoord + vec2(0.0,  uTexelSize.y)).rgb, luma);
        float edge = abs(lR - lL) + abs(lD - lU);
        if (edge > 0.22) {
            outColor = mix(outColor, vec3(0.0, 1.0, 0.40), smoothstep(0.22, 0.42, edge));
        }
    }
    fragColor = vec4(outColor, 1.0);
}
"""
}
