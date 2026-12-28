// sable sub-levels: vanilla chunk shaders, added by compat/SableShaders (veil include, no preprocessor lines).
// same lookup and tint as polychrome.glsl. must match LightVolume (beginShip, beginSingleBlocks, shipSection,
// pageIndex) and field/HueField.pack

// w: 0 uncolored, 1 sub-level chunk (xyz origin block of the plot section drawn, vertices relative to it),
// 2 single-block sub-levels (xyz camera block, world hue)
uniform ivec4 CL_Camera;
uniform vec4 CL_Params;  // xyz camera pos - block pos (mode 2), w saturation
uniform ivec4 CL_Ship;  // min section of the sub-level's page box, w its first page
uniform ivec4 CL_ShipSize;  // box size in sections
uniform mat4 CL_InvViewProj;  // mode 2: screen back to camera relative
uniform ivec4 CL_Window;  // mode 2: world window, as in polychrome.glsl
uniform isamplerBuffer CL_Pages;
uniform usamplerBuffer CL_Cells;

uint cl_ship_cell(ivec3 coarse) {
    ivec3 section = coarse >> 3;
    int page;
    if (CL_Camera.w == 1) {
        ivec3 local = section - CL_Ship.xyz;
        if (any(lessThan(local, ivec3(0))) || any(greaterThanEqual(local, CL_ShipSize.xyz))) {
            return 0u;
        }
        page = CL_Ship.w + local.x + CL_ShipSize.x * (local.z + CL_ShipSize.z * local.y);
    } else {
        // main window, as cl_cell in polychrome.glsl
        ivec2 d = abs(section.xz - (CL_Camera.xz >> 4));
        int y = section.y - CL_Window.z;
        if (d.x > CL_Window.x || d.y > CL_Window.x || y < 0 || y >= CL_Window.w) {
            return 0u;
        }
        int mask = (1 << CL_Window.y) - 1;
        page = (section.x & mask) | ((section.z & mask) << CL_Window.y) | (y << (2 * CL_Window.y));
    }
    int slot = texelFetch(CL_Pages, page).r;
    if (slot < 0) {
        return 0u;
    }
    ivec3 local = coarse & 7;
    return texelFetch(CL_Cells, (slot << 9) | (local.y << 6) | (local.z << 3) | local.x).r;
}

// relative = to the section origin (mode 1) or the camera block (mode 2: camera relative + CL_Params.xyz)
vec3 cl_ship_hue(vec3 relative) {
    vec3 s = relative - 0.5;
    vec3 base = floor(s);
    vec3 f = s - base;
    ivec3 block = ivec3(base) + CL_Camera.xyz;

    vec3 sum = vec3(0.0);
    for (int i = 0; i < 8; i++) {
        ivec3 o = ivec3(i & 1, (i >> 1) & 1, (i >> 2) & 1);
        ivec3 b = block + o;
        uint bits = cl_ship_cell(b >> 1);
        int bit = (b.x & 1) | ((b.y & 1) << 1) | ((b.z & 1) << 2);
        if (((bits >> uint(24 + bit)) & 1u) != 0u) {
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

// factor for vertexColor (Color * lightmap): only what block light adds over sky light gets recolored, never brighter
vec3 cl_ship_tint(sampler2D lightMap, ivec2 uv2, vec3 sectionRelative, vec4 clip) {
    if (CL_Camera.w == 0) {
        return vec3(1.0);
    }
    vec3 relative = sectionRelative;
    if (CL_Camera.w == 2) {
        vec4 back = CL_InvViewProj * clip;
        relative = back.xyz / back.w + CL_Params.xyz;
    }
    vec2 coord = clamp(vec2(uv2) / 256.0, vec2(0.5 / 16.0), vec2(15.5 / 16.0));
    vec3 lit = texture(lightMap, coord).rgb;
    vec3 tint = mix(vec3(1.0), cl_ship_hue(relative), CL_Params.w);
    vec3 skyOnly = min(texture(lightMap, vec2(0.5 / 16.0, coord.y)).rgb, lit);
    return (skyOnly + (lit - skyOnly) * tint) / max(lit, vec3(1.0 / 255.0));
}
