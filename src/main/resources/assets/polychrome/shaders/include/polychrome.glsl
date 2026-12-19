#ifndef POLYCHROME_GLSL
#define POLYCHROME_GLSL

// recolors the block light part of a lightmap sample with the hue around a position, brightness stays the lightmap's.
// must match gpu/LightVolume (layout) and field/HueField.pack (encoding)

#ifdef POLYCHROME

// CL_RAW_GL: raw GL renderers (nvidium) set these by location, must match LightVolume.bindRawGl.
// plain uniforms there: nvidium turns on bindless uniform buffers, which ignore normal buffer bindings
#ifdef CL_RAW_GL
layout(location = 120) uniform ivec4 CL_Camera;
layout(location = 121) uniform vec4 CL_Params;
#else
layout(std140) uniform CL_Header {
    ivec4 CL_Camera;  // xyz camera block, w 1 if this draw is the world
    vec4 CL_Params;  // xyz camera pos - block pos, w saturation
};
#endif

#ifdef CL_RAW_GL
layout(binding = 13) uniform isamplerBuffer CL_Pages;
layout(binding = 14) uniform usamplerBuffer CL_Cells;
#else
uniform isamplerBuffer CL_Pages;
uniform usamplerBuffer CL_Cells;
#endif

// one cell = 2x2x2 blocks: hue in the low 24 bits, which of its blocks are lit in the top 8. 0 = none
uint cl_cell(ivec3 coarse, ivec3 cameraSection) {
    ivec3 section = coarse >> 3;
    ivec3 d = abs(section - cameraSection);
    if (d.x > 15 || d.y > 15 || d.z > 15) {
        return 0u;
    }
    int page = (section.x & 31) | ((section.z & 31) << 5) | ((section.y & 31) << 10);
    int slot = texelFetch(CL_Pages, page).r;
    if (slot < 0) {
        return 0u;
    }
    ivec3 local = coarse & 7;
    return texelFetch(CL_Cells, (slot << 9) | (local.y << 6) | (local.z << 3) | local.x).r;
}

// trilinear over the 8 blocks around it, unlit ones (walls, other side of a wall) add nothing, each lit
// block takes its cell's hue. camera relative for precision
vec3 cl_hue(vec3 cameraRelative) {
    ivec3 cameraBlock = CL_Camera.xyz;
    vec3 s = cameraRelative + CL_Params.xyz - 0.5;
    vec3 base = floor(s);
    vec3 f = s - base;
    ivec3 block = ivec3(base) + cameraBlock;
    ivec3 cameraSection = cameraBlock >> 4;

    vec3 sum = vec3(0.0);
    for (int i = 0; i < 8; i++) {
        ivec3 o = ivec3(i & 1, (i >> 1) & 1, (i >> 2) & 1);
        ivec3 b = block + o;
        uint bits = cl_cell(b >> 1, cameraSection);
        int bit = (b.x & 1) | ((b.y & 1) << 1) | ((b.z & 1) << 2);
        if (((bits >> (24 + bit)) & 1u) != 0u) {
            vec3 w = mix(vec3(1.0) - f, f, vec3(o));
            sum += (w.x * w.y * w.z) * vec3(float((bits >> 16u) & 255u), float((bits >> 8u) & 255u), float(bits & 255u));
        }
    }

    float peak = max(sum.r, max(sum.g, sum.b));
    if (peak <= 0.0) {
        return vec3(1.0);
    }
    return sum / peak;
}

// lit = lightmap sample. only what block light adds over sky light gets recolored, never brighter than lit
vec4 cl_tint(sampler2D lightMap, vec2 lightCoord, vec4 lit, vec3 cameraRelative) {
    if (CL_Camera.w == 0) {
        return lit;
    }
    // sources own blocks have no color on the GPU (HueField.pack) so lava doesnt tint itself
    vec3 tint = mix(vec3(1.0), cl_hue(cameraRelative), CL_Params.w);
    vec3 skyOnly = min(texture(lightMap, vec2(0.5 / 16.0, lightCoord.y)).rgb, lit.rgb);
    return vec4(skyOnly + (lit.rgb - skyOnly) * tint, lit.a);
}

#endif

#endif
