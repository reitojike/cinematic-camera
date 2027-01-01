#version 320 es
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp isampler2D;

#include "common/color.glsl"

uniform sampler2D s_character;
uniform sampler2D s_faceMask;
uniform bool u_hasFaceMask;

float faceWeight(ivec2 pixel) {
    return u_hasFaceMask ? texelFetch(s_faceMask, pixel, 0).r : 0.0;
}

#include "look/skin_chroma_cap.glsl"
