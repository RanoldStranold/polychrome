// colored block light on distant horizons LODs, inserted into its terrain fragment shader by DhCompat.
// texel buffer, layout must match far/FarTable, encoding field/Rgb9e5. lookup same as the voxy one

// only in distant horizons' terrain pipeline (MixinRenderPipelineBuilder adds the define and the buffer)
uniform usamplerBuffer CL_Far;

uint cl_farAt(uint i) {
    return texelFetch(CL_Far, int(i)).r;
}

vec3 cl_farDecode(uint bits) {
    float scale = exp2(float(bits >> 27u) - 24.0);
    return vec3(float(bits & 511u), float((bits >> 9u) & 511u), float((bits >> 18u) & 511u)) * scale;
}

// bitCount needs GLSL 4.0, DH's shaders are 3.3
uint cl_bitCount(uint v) {
    v = v - ((v >> 1u) & 0x55555555u);
    v = (v & 0x33333333u) + ((v >> 2u) & 0x33333333u);
    return (((v + (v >> 4u)) & 0x0F0F0F0Fu) * 0x01010101u) >> 24u;
}

// start of a section's 8 cells in cl_far, 0xFFFFFFFF if not on the GPU.
// ring of 512 x 512 columns from int 8, data from 8 + 512 * 512 * 4
uint cl_farSection(ivec3 s) {
    uint bit = uint(s.y - int(cl_farAt(0u)));
    if (bit >= 64u) {
        return 0xFFFFFFFFu;
    }
    uint e = 8u + ((uint(s.z & 511) << 9) | uint(s.x & 511)) * 4u;
    // first slot in the low 23 bits, above it which column of those sharing the entry
    uint first = cl_farAt(e);
    if ((first >> 23u) != ((uint(s.x >> 9) & 15u) | ((uint(s.z >> 9) & 15u) << 4u))) {
        return 0xFFFFFFFFu;
    }
    uint lo = cl_farAt(e + 1u);
    uint rank;
    if (bit < 32u) {
        if (((lo >> bit) & 1u) == 0u) {
            return 0xFFFFFFFFu;
        }
        rank = cl_bitCount(lo & ((1u << bit) - 1u));
    } else {
        uint hi = cl_farAt(e + 2u);
        uint b = bit - 32u;
        if (((hi >> b) & 1u) == 0u) {
            return 0xFFFFFFFFu;
        }
        rank = cl_bitCount(lo) + cl_bitCount(hi & ((1u << b) - 1u));
    }
    return 1048584u + ((first & 0x7FFFFFu) + rank) * 8u;
}

// white if unknown. trilinear over the 8 nearest 8x8x8 cells, whole section if none of them is lit
vec3 cl_farHue(ivec3 b) {
    vec3 f = (vec3(b) + 0.5) / 8.0 - 0.5;
    ivec3 base = ivec3(floor(f));
    vec3 t = f - vec3(base);
    vec3 c = vec3(0.0);
    ivec3 cachedSection = ivec3(0x7FFFFFFF);
    uint cachedData = 0xFFFFFFFFu;
    for (int k = 0; k < 8; k++) {
        ivec3 o = ivec3(k & 1, (k >> 1) & 1, (k >> 2) & 1);
        ivec3 cell = base + o;
        ivec3 s = cell >> 1;
        if (s != cachedSection) {
            cachedSection = s;
            cachedData = cl_farSection(s);
        }
        if (cachedData != 0xFFFFFFFFu) {
            vec3 w = mix(vec3(1.0) - t, t, vec3(o));
            uint index = (uint(cell.y & 1) << 2) | (uint(cell.z & 1) << 1) | uint(cell.x & 1);
            c += (w.x * w.y * w.z) * cl_farDecode(cl_farAt(cachedData + index));
        }
    }
    if (max(c.r, max(c.g, c.b)) <= 0.0) {
        uint data = cl_farSection(b >> 4);
        if (data != 0xFFFFFFFFu) {
            for (uint k = 0u; k < 8u; k++) {
                c += cl_farDecode(cl_farAt(data + k));
            }
        }
    }
    float peak = max(c.r, max(c.g, c.b));
    return peak > 0.0 ? c / peak : vec3(1.0);
}

// multiplier for the LOD's color: only what block light adds over sky light gets the hue, never above 1.
// lightUv = (block, sky) lightmap coordinate, base + local = the fragment's world position, face = dh normal index
vec3 cl_dhTint(sampler2D lightMap, vec2 lightUv, ivec3 base, vec3 local, uint face) {
    // block light 0, or off
    if (lightUv.x < 1.0 / 16.0 || cl_farAt(2u) == 0u) {
        return vec3(1.0);
    }
    // block in front of the face: 0 down, 1 up, 2 north, 3 south, 4 west, 5 east
    vec3 normal = face == 0u ? vec3(0.0, -1.0, 0.0) : face == 1u ? vec3(0.0, 1.0, 0.0)
            : face == 2u ? vec3(0.0, 0.0, -1.0) : face == 3u ? vec3(0.0, 0.0, 1.0)
            : face == 4u ? vec3(-1.0, 0.0, 0.0) : vec3(1.0, 0.0, 0.0);
    ivec3 b = base + ivec3(floor(local + normal * 0.5));
    vec3 tint = mix(vec3(1.0), cl_farHue(b), uintBitsToFloat(cl_farAt(1u)));
    vec3 lit = texture(lightMap, lightUv).rgb;
    vec3 skyOnly = min(texture(lightMap, vec2(0.5 / 16.0, lightUv.y)).rgb, lit);
    return (skyOnly + (lit - skyOnly) * tint) / max(lit, vec3(1.0 / 1024.0));
}
