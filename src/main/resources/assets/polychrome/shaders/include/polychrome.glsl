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
layout(location = 122) uniform ivec4 CL_Window;
#else
layout(std140) uniform CL_Header {
    ivec4 CL_Camera;  // xyz camera block, w 1 if this draw is the world
    vec4 CL_Params;  // xyz camera pos - block pos, w saturation
    ivec4 CL_Window;  // x radius in sections, y x/z page bits, z lowest section y, w sections high
};
#endif

#ifdef CL_RAW_GL
layout(binding = 13) uniform isamplerBuffer CL_Pages;
layout(binding = 14) uniform usamplerBuffer CL_Cells;
#else
uniform isamplerBuffer CL_Pages;
uniform usamplerBuffer CL_Cells;
#endif

// one cell = 2x2x2 blocks: hue in the low 24 bits, which of its blocks are lit in the top 8. 0 = none.
// first cell of a section in CL_Cells, below 0 outside the window or without color
int cl_section(ivec3 section, ivec3 cameraSection) {
    ivec2 d = abs(section.xz - cameraSection.xz);
    int y = section.y - CL_Window.z;
    if (d.x > CL_Window.x || d.y > CL_Window.x || y < 0 || y >= CL_Window.w) {
        return -1;
    }
    int mask = (1 << CL_Window.y) - 1;
    int page = (section.x & mask) | ((section.z & mask) << CL_Window.y) | (y << (2 * CL_Window.y));
    return texelFetch(CL_Pages, page).r << 9;
}

// trilinear over the 8 blocks around it, unlit ones add nothing. camera relative for precision.
// all cells fetched together, dont chain the fetches
vec3 cl_hue(vec3 cameraRelative) {
    ivec3 cameraBlock = CL_Camera.xyz;
    vec3 s = cameraRelative + CL_Params.xyz - 0.5;
    vec3 base = floor(s);
    vec3 f = s - base;
    ivec3 block = ivec3(base) + cameraBlock;
    ivec3 cameraSection = cameraBlock >> 4;

    ivec3 c0 = block >> 1, c1 = (block + 1) >> 1;
    ivec3 s0 = c0 >> 3, s1 = c1 >> 3;
    ivec3 l0 = (c0 & 7) << ivec3(0, 6, 3), l1 = (c1 & 7) << ivec3(0, 6, 3);
    uint cells[8];
    if (s0 == s1) {
        int at = cl_section(s0, cameraSection);
        if (at < 0) {
            return vec3(1.0);
        }
        for (int i = 0; i < 8; i++) {
            ivec3 o = ivec3(i & 1, (i >> 1) & 1, (i >> 2) & 1);
            ivec3 l = l0 + (l1 - l0) * o;
            cells[i] = texelFetch(CL_Cells, at | l.x | l.y | l.z).r;
        }
    } else {
        for (int i = 0; i < 8; i++) {
            ivec3 o = ivec3(i & 1, (i >> 1) & 1, (i >> 2) & 1);
            ivec3 l = l0 + (l1 - l0) * o;
            int at = cl_section(s0 + (s1 - s0) * o, cameraSection);
            cells[i] = at < 0 ? 0u : texelFetch(CL_Cells, at | l.x | l.y | l.z).r;
        }
    }

    vec3 sum = vec3(0.0);
    for (int i = 0; i < 8; i++) {
        ivec3 o = ivec3(i & 1, (i >> 1) & 1, (i >> 2) & 1);
        ivec3 b = block + o;
        uint bits = cells[i];
        int bit = (b.x & 1) | ((b.y & 1) << 1) | ((b.z & 1) << 2);
        float lit = float((bits >> (24 + bit)) & 1u);
        vec3 w = mix(vec3(1.0) - f, f, vec3(o));
        sum += (w.x * w.y * w.z * lit) * vec3(float((bits >> 16u) & 255u), float((bits >> 8u) & 255u), float(bits & 255u));
    }

    float peak = max(sum.r, max(sum.g, sum.b));
    if (peak <= 0.0) {
        return vec3(1.0);
    }
    return sum / peak;
}

// lit = lightmap sample. only what block light adds over sky light gets recolored, never brighter than lit
vec4 cl_tint(sampler2D lightMap, vec2 lightCoord, vec4 lit, vec3 cameraRelative) {
    // no block light at this vertex (lightmap column 0): lit is sky light only, nothing to recolor
    if (lightCoord.x < 8.5 / 256.0 || CL_Camera.w == 0) {
        return lit;
    }
    // full-cube sources' own blocks have no color on the GPU (HueField.pack), so glowstone doesnt tint itself
    vec3 tint = mix(vec3(1.0), cl_hue(cameraRelative), CL_Params.w);
    vec3 skyOnly = min(texture(lightMap, vec2(0.5 / 16.0, lightCoord.y)).rgb, lit.rgb);
    return vec4(skyOnly + (lit.rgb - skyOnly) * tint, lit.a);
}

#endif

#endif
