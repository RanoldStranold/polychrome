package net.ranold.polychrome.shader;

import net.minecraft.resources.ResourceLocation;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.gpu.LightVolume;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

// text patch on sodium's terrain vertex shader as it's read. each anchor line has to exist exactly once, if one is
// missing (sodium changed it) the shader is left alone and just has no color
public final class ShaderPatcher {

    private static final ResourceLocation SODIUM_TERRAIN = ResourceLocation.fromNamespaceAndPath("sodium", "blocks/block_layer_opaque.vsh");
    private static final String SODIUM_IMPORT = "#import <sodium:include/chunk_vertex.glsl>";
    private static final String SODIUM_LIGHT = "v_Color = _vert_color * texture(u_LightTex, _vert_tex_light_coord);";
    private static final String INCLUDE = "assets/polychrome/shaders/include/polychrome.glsl";

    // last Sodium terrain load matched, for the feature check
    public static volatile boolean sodiumTerrainColored;

    private ShaderPatcher() {
    }

    public static String patch(ResourceLocation name, String source) {
        if (!name.equals(SODIUM_TERRAIN)) {
            return source;
        }
        if (count(source, SODIUM_IMPORT) != 1 || count(source, SODIUM_LIGHT) != 1) {
            Polychrome.LOGGER.warn("Not coloring Sodium terrain: shader {} no longer matches", name);
            sodiumTerrainColored = false;
            return source;
        }
        // inlined: sodium's #import only reads its own loader's classpath
        String patched = source.replace(SODIUM_IMPORT, SODIUM_IMPORT + "\n#define POLYCHROME\n" + include());
        patched = patched.replace(SODIUM_LIGHT,
                """
                v_Color = _vert_color * texture(u_LightTex, _vert_tex_light_coord);
                    if ((_material_params & 0x80u) == 0u)  // not lava, see MixinSodiumFluidRenderer
                    v_Color = _vert_color * cl_tint(u_LightTex, _vert_tex_light_coord, texture(u_LightTex, _vert_tex_light_coord), position);""");
        Polychrome.LOGGER.info("Colored Sodium terrain shader");
        sodiumTerrainColored = true;
        LightVolume.programsChanged();
        return patched;
    }

    private static final String NVIDIUM_BEFORE = "vec4 sampleLight(vec2 uv) {";
    private static final String NVIDIUM_LIGHT = "tint *= sampleLight(decodeLightUV(V));";

    // last load of each acedium terrain mesh shader matched, for the feature check
    public static volatile boolean nvidiumSolidColored, nvidiumTranslucentColored;

    // acedium draws terrain with its own mesh shaders and keeps sodium's material bits. pos is region relative there
    public static String patchNvidium(ResourceLocation name, String source) {
        boolean solid = name.getPath().equals("terrain/mesh.glsl");
        if (!name.getNamespace().equals("nvidium") || !solid && !name.getPath().equals("terrain/translucent/mesh.glsl")) {
            return source;
        }
        boolean matches = count(source, NVIDIUM_BEFORE) == 1 && count(source, NVIDIUM_LIGHT) == 1 && count(source, "vec3 pos = decodeVertexPosition(V)") == 1;
        if (solid) {
            nvidiumSolidColored = matches;
        } else {
            nvidiumTranslucentColored = matches;
        }
        if (!matches) {
            Polychrome.LOGGER.warn("Not coloring Acedium terrain: shader {} no longer matches", name);
            return source;
        }
        String patched = source.replace(NVIDIUM_BEFORE, "#define POLYCHROME\n" + include() + "\n" + NVIDIUM_BEFORE).replace(NVIDIUM_LIGHT,
                """
                vec4 cl_lit = sampleLight(decodeLightUV(V));
                    if ((decodeVertexMaterial(V) & 0x80u) == 0u)  // not lava, see MixinSodiumFluidRenderer
                    cl_lit = cl_tint(tex_light, decodeLightUV(V), cl_lit, pos + subchunkOffset.xyz);
                    tint *= cl_lit;""");
        Polychrome.LOGGER.info("Colored Acedium shader {}", name.getPath());
        LightVolume.programsChanged();
        return patched;
    }

    private static final String TEXEL = "texelFetch(Sampler2, UV2 / 16, 0)";
    private static final String SAMPLE = "minecraft_sample_lightmap(Sampler2, UV2)";
    private static final String VANILLA = """
            // vanilla style lightmap read: same tint as terrain, from the integer light coordinate
            vec4 cl_vanilla(sampler2D lightMap, ivec2 uv, vec4 lit, vec3 cameraRelative) {
                vec2 coord = clamp(vec2(uv) / 256.0 + 0.5 / 16.0, vec2(0.5 / 16.0), vec2(15.5 / 16.0));
                return cl_tint(lightMap, coord, lit, cameraRelative);
            }
            """;
    // vanilla shaders patched since start, for the feature check
    public static volatile int vanillaColored;

    // vanilla core vertex shaders that read the lightmap (entities, particles, block entities, text). chunk shaders
    // (ChunkOffset) are sodium's and sable's. Position is camera relative there
    public static String patchVanilla(String name, String source) {
        if (source.contains("ChunkOffset") || source.contains("CL_Camera") || !(source.contains(TEXEL) || source.contains(SAMPLE))) {
            return source;
        }
        int version = source.indexOf("#version");
        int lineEnd = version < 0 ? -1 : source.indexOf('\n', version);
        if (lineEnd < 0 || !source.contains("in vec3 Position;")) {
            Polychrome.LOGGER.warn("Not coloring shader {}: no #version line or Position input", name);
            return source;
        }
        String patched = source.substring(0, lineEnd + 1) + "#define POLYCHROME\n" + include() + VANILLA + source.substring(lineEnd + 1);
        patched = patched.replace(TEXEL, "cl_vanilla(Sampler2, UV2, " + TEXEL + ", Position)")
                .replace(SAMPLE, "cl_vanilla(Sampler2, UV2, " + SAMPLE + ", Position)");
        vanillaColored++;
        LightVolume.programsChanged();
        return patched;
    }

    private static String include() {
        try (InputStream in = ShaderPatcher.class.getClassLoader().getResourceAsStream(INCLUDE)) {
            if (in == null) {
                throw new IllegalStateException("missing " + INCLUDE);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("can't read " + INCLUDE, e);
        }
    }

    private static int count(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }
}
