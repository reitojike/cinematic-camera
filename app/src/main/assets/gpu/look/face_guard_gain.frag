#version 320 es
precision highp float;
precision highp sampler2D;

uniform sampler2D s_glowed;
uniform float u_factor;
layout(location = 0) out vec4 o_color;

void main() {
    vec3 rgb = texelFetch(s_glowed, ivec2(gl_FragCoord.xy), 0).rgb;
    o_color = vec4(rgb * u_factor, 1.0);
}
