package com.cutbypham.tinycam

/**
 * OpenGL ES 3.0 shaders for real-time 3D LUT sampling.
 * - Preview shader: 1 OES sample + hardware trilinear 3D LUT + derivative-based focus peaking (0 extra fetches).
 * - Record shader: exact tetrahedral 3D LUT via texelFetch (no peaking, zero precision drift).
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

    const val FRAGMENT_SHADER_PREVIEW = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
precision mediump sampler3D;

in highp vec2 vTexCoord;
out vec4 fragColor;

uniform samplerExternalOES uCameraTex;
uniform sampler3D uLutTex;
uniform float uLutScale;
uniform float uLutOffset;
uniform float uLutEnabled;

void main() {
    vec3 src = texture(uCameraTex, vTexCoord).rgb;
    vec3 outColor = (uLutEnabled > 0.5)
        ? texture(uLutTex, clamp(src, 0.0, 1.0) * uLutScale + uLutOffset).rgb
        : src;

    // Always-on neon-green focus peaking via screen-space derivatives (0 extra OES taps)
    highp float l = dot(src, vec3(0.2126, 0.7152, 0.0722));
    highp float edge = abs(dFdx(l)) + abs(dFdy(l));
    if (edge > 0.14) {
        outColor = mix(outColor, vec3(0.0, 1.0, 0.40), smoothstep(0.14, 0.28, edge));
    }
    fragColor = vec4(outColor, 1.0);
}
"""

    const val FRAGMENT_SHADER_RECORD = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
precision highp int;
precision mediump sampler3D;

in highp vec2 vTexCoord;
out vec4 fragColor;

uniform samplerExternalOES uCameraTex;
uniform sampler3D uLutTex;
uniform float uLutSize;
uniform float uLutEnabled;

vec3 sampleLutTetrahedral(vec3 color) {
    vec3 c = clamp(color, 0.0, 1.0);
    float maxIdx = uLutSize - 1.0;
    vec3 scaled = c * maxIdx;
    vec3 baseF = floor(scaled);
    vec3 f = scaled - baseF;
    ivec3 b0 = ivec3(baseF);
    ivec3 maxI = ivec3(int(maxIdx));
    ivec3 b1 = min(b0 + ivec3(1), maxI);

    vec3 c000 = texelFetch(uLutTex, b0, 0).rgb;
    vec3 c111 = texelFetch(uLutTex, b1, 0).rgb;

    if (f.r > f.g) {
        if (f.g > f.b) {
            vec3 c100 = texelFetch(uLutTex, ivec3(b1.x, b0.y, b0.z), 0).rgb;
            vec3 c110 = texelFetch(uLutTex, ivec3(b1.x, b1.y, b0.z), 0).rgb;
            return c000 + f.r * (c100 - c000) + f.g * (c110 - c100) + f.b * (c111 - c110);
        } else if (f.r > f.b) {
            vec3 c100 = texelFetch(uLutTex, ivec3(b1.x, b0.y, b0.z), 0).rgb;
            vec3 c101 = texelFetch(uLutTex, ivec3(b1.x, b0.y, b1.z), 0).rgb;
            return c000 + f.r * (c100 - c000) + f.b * (c101 - c100) + f.g * (c111 - c101);
        } else {
            vec3 c001 = texelFetch(uLutTex, ivec3(b0.x, b0.y, b1.z), 0).rgb;
            vec3 c101 = texelFetch(uLutTex, ivec3(b1.x, b0.y, b1.z), 0).rgb;
            return c000 + f.b * (c001 - c000) + f.r * (c101 - c001) + f.g * (c111 - c101);
        }
    } else {
        if (f.b > f.g) {
            vec3 c001 = texelFetch(uLutTex, ivec3(b0.x, b0.y, b1.z), 0).rgb;
            vec3 c011 = texelFetch(uLutTex, ivec3(b0.x, b1.y, b1.z), 0).rgb;
            return c000 + f.b * (c001 - c000) + f.g * (c011 - c001) + f.r * (c111 - c011);
        } else if (f.b > f.r) {
            vec3 c010 = texelFetch(uLutTex, ivec3(b0.x, b1.y, b0.z), 0).rgb;
            vec3 c011 = texelFetch(uLutTex, ivec3(b0.x, b1.y, b1.z), 0).rgb;
            return c000 + f.g * (c010 - c000) + f.b * (c011 - c010) + f.r * (c111 - c011);
        } else {
            vec3 c010 = texelFetch(uLutTex, ivec3(b0.x, b1.y, b0.z), 0).rgb;
            vec3 c110 = texelFetch(uLutTex, ivec3(b1.x, b1.y, b0.z), 0).rgb;
            return c000 + f.g * (c010 - c000) + f.r * (c110 - c010) + f.b * (c111 - c110);
        }
    }
}

void main() {
    vec3 src = texture(uCameraTex, vTexCoord).rgb;
    vec3 outColor = (uLutEnabled > 0.5) ? sampleLutTetrahedral(src) : src;
    fragColor = vec4(outColor, 1.0);
}
"""
}
