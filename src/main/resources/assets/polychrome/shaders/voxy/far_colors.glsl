// colored block light on voxy LODs, inserted into lod/quad_util.glsl by VoxyCompat.
// layout must match far/FarTable, encoding field/Rgb9e5
#ifdef LIGHTING_SAMPLER_BINDING

layout(binding = 9, std430) readonly restrict buffer CL_FarColors {
    uvec4 cl_far[];
};

// block in front of the quad's face, set in setupQuad
ivec3 cl_quadBlock = ivec3(0);
uint cl_quadLevel = 0u;

ivec3 cl_faceBlock(ivec3 lodPos, uint lodLevel, vec3 voxel, uint face) {
    int size = 1 << lodLevel;
    ivec3 start = ((lodPos << lodLevel) << 5) + ivec3(voxel) * size;
    ivec3 normal = face == 0u ? ivec3(0, -1, 0) : face == 1u ? ivec3(0, 1, 0)
            : face == 2u ? ivec3(0, 0, -1) : face == 3u ? ivec3(0, 0, 1)
            : face == 4u ? ivec3(-1, 0, 0) : ivec3(1, 0, 0);
    return start + ivec3(size / 2) + normal * size;
}

vec3 cl_farDecode(uint bits) {
    float scale = exp2(float(bits >> 27u) - 24.0);
    return vec3(float(bits & 511u), float((bits >> 9u) & 511u), float((bits >> 18u) & 511u)) * scale;
}

// ring of 512 x 512 columns from entry 2, data after it
uvec4 cl_farColumn(ivec2 s) {
    return cl_far[2u + ((uint(s.y & 511) << 9) | uint(s.x & 511))];
}

// first of a section's two entries (4 cells each), 0xFFFFFFFF if not on the GPU
uint cl_farSection(uvec4 column, ivec3 s, int minY) {
    uint bit = uint(s.y - minY);
    // first slot in the low 23 bits, above it which column of those sharing the entry
    if (bit >= 64u || (column.x >> 23u) != ((uint(s.x >> 9) & 15u) | ((uint(s.z >> 9) & 15u) << 4u))) {
        return 0xFFFFFFFFu;
    }
    bool high = bit >= 32u;
    uint b = bit & 31u;
    uint word = high ? column.z : column.y;
    if (((word >> b) & 1u) == 0u) {
        return 0xFFFFFFFFu;
    }
    uint rank = uint(bitCount(word & ((1u << b) - 1u))) + (high ? uint(bitCount(column.y)) : 0u);
    return 262146u + ((column.x & 0x7FFFFFu) + rank) * 2u;
}

vec3 cl_farWhole(uint data) {
    uvec4 low = cl_far[data], up = cl_far[data + 1u];
    vec3 sum = vec3(0.0);
    for (int k = 0; k < 4; k++) {
        sum += cl_farDecode(low[k]);
    }
    for (int k = 0; k < 4; k++) {
        sum += cl_farDecode(up[k]);
    }
    return sum;
}

// white if unknown. trilinear over the 8 nearest 8x8x8 cells so lights fade into each other instead of 8 block steps
vec3 cl_farHue(ivec3 b) {
    int minY = int(cl_far[0].x);
    // voxel of 8 blocks = one cell, 16+ = whole section: never blend wider than the voxel itself
    if (cl_quadLevel >= 3u) {
        ivec3 section = b >> 4;
        uint data = cl_farSection(cl_farColumn(section.xz), section, minY);
        if (data == 0xFFFFFFFFu) {
            return vec3(1.0);
        }
        vec3 s = cl_quadLevel == 3u
                ? cl_farDecode(cl_far[data + (uint(b.y >> 3) & 1u)][(uint(b.z >> 3) & 1u) << 1 | (uint(b.x >> 3) & 1u)])
                : cl_farWhole(data);
        float m = max(s.r, max(s.g, s.b));
        return m > 0.0 ? s / m : vec3(1.0);
    }
    vec3 f = (vec3(b) + 0.5) / 8.0 - 0.5;
    ivec3 base = ivec3(floor(f));
    vec3 t = f - vec3(base);
    // columns together, then cells together: loads that do not wait for each other overlap on the GPU
    ivec3 s0 = base >> 1, s1 = (base + 1) >> 1;
    uvec4 columns[4];
    for (int k = 0; k < 4; k++) {
        columns[k] = cl_farColumn(ivec2((k & 1) == 0 ? s0.x : s1.x, (k & 2) == 0 ? s0.z : s1.z));
    }
    uint cells[8];
    for (int k = 0; k < 8; k++) {
        ivec3 cell = base + ivec3(k & 1, (k >> 1) & 1, (k >> 2) & 1);
        uint data = cl_farSection(columns[(k & 1) | ((k >> 2) & 1) << 1], cell >> 1, minY);
        cells[k] = data == 0xFFFFFFFFu ? 0u : cl_far[data + (uint(cell.y) & 1u)][(uint(cell.z) & 1u) << 1 | (uint(cell.x) & 1u)];
    }
    vec3 c = vec3(0.0);
    for (int k = 0; k < 8; k++) {
        vec3 w = mix(vec3(1.0) - t, t, vec3(ivec3(k & 1, (k >> 1) & 1, (k >> 2) & 1)));
        c += (w.x * w.y * w.z) * cl_farDecode(cells[k]);
    }
    if (max(c.r, max(c.g, c.b)) <= 0.0) {
        // no lit cell nearby (quad coarser than 8 blocks): use the whole section
        ivec3 section = b >> 4;
        uint data = cl_farSection(cl_farColumn(section.xz), section, minY);
        if (data != 0xFFFFFFFFu) {
            c = cl_farWhole(data);
        }
    }
    float peak = max(c.r, max(c.g, c.b));
    return peak > 0.0 ? c / peak : vec3(1.0);
}

// only what block light adds over sky light, same as near terrain
vec4 cl_farTint(vec4 lit, uint lightId) {
    if (cl_far[0].z == 0u || (lightId >> 4) == 0u) {
        return lit;
    }
    vec3 skyOnly = min(textureLod(lightSampler, getLightmapUv(lightId & 0xFu), 0).rgb, lit.rgb);
    vec3 tint = mix(vec3(1.0), cl_farHue(cl_quadBlock), uintBitsToFloat(cl_far[0].y));
    return vec4(skyOnly + (lit.rgb - skyOnly) * tint, lit.a);
}

#endif
