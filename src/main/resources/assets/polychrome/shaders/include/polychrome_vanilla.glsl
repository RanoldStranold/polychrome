#ifndef POLYCHROME_VANILLA_GLSL
#define POLYCHROME_VANILLA_GLSL

// drop in for vanilla sample_lightmap() plus camera relative position. without the polychrome define it's vanilla

#include <polychrome:polychrome.glsl>

// terrain: light as 0..1
vec4 cl_sample_lightmap(sampler2D lightMap, vec2 uv, vec3 cameraRelative) {
    vec4 lit = sample_lightmap(lightMap, uv);
#ifdef POLYCHROME
    if (uv.x > 240.5 / 255.0) {
        return lit;  // lava keeps its own look, see MixinFluidRenderer
    }
    vec2 coord = clamp(uv + 0.5 / 16.0, vec2(0.5 / 16.0), vec2(15.5 / 16.0));
    lit = cl_tint(lightMap, coord, lit, cameraRelative);
#endif
    return lit;
}

// everything else: light as 0..240
vec4 cl_sample_lightmap(sampler2D lightMap, ivec2 uv, vec3 cameraRelative) {
    return cl_sample_lightmap(lightMap, uv / 255.0, cameraRelative);
}

#endif
