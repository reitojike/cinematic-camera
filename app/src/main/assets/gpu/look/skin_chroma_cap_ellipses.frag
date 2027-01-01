#version 320 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp isampler2D;

#include "common/color.glsl"

uniform sampler2D s_character;
uniform int u_originY;
uniform int u_faceCount;
uniform vec2 u_center[6];
uniform vec2 u_radius[6];

float faceWeight(ivec2 pixel) {
    vec2 center = vec2(pixel + ivec2(0, u_originY)) + 0.5;
    float weight = 0.0;
    for (int i = 0; i < u_faceCount; ++i) {
        float r = length((center - u_center[i]) / u_radius[i]);
        weight = max(weight, clamp((1.25 - r) / 0.35, 0.0, 1.0));
    }
    return weight;
}

#include "look/skin_chroma_cap.glsl"
