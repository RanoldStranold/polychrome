package net.ranold.polychrome.compat;

import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.frontend.shaders.GlslCompiler;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import net.ranold.polychrome.Polychrome;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

// distant horizons LODs (drawn through the game's pipeline on 26.3): its terrain shaders get the far color lookup per
// pixel behind DEFINE, which only its terrain pipeline gets, with the table (MixinRenderPipelineBuilder). bound with its
// lightmap (MixinFrontendRenderPass). OpenGL and vulkan. only loaded with distant horizons
public final class DhCompat {

    private static final String VERT = "terrain/blaze/vert";
    private static final String FRAG = "terrain/blaze/frag";

    // checked against dh 3.4.1. GLSL names are swapped there: "skyLight" is the block light (lightmap U)
    private static final String VERT_OUT = "layout(location = 8) flat out uint vUsesModelUv;";
    private static final String VERT_LIGHT = "float blockLight = (mod(float(lights), 16.0)+0.5) / 16.0;";
    private static final String FRAG_VERSION = "#version 330";
    private static final String FRAG_OUT = "layout(location = 0) out vec4 fragColor;";
    private static final String FRAG_START = "fragColor = vertexColor;";

    private static @Nullable String snippet;
    public static final String DEFINE = "POLYCHROME_DH";
    public static final Identifier TERRAIN_VERT = Identifier.fromNamespaceAndPath("distanthorizons", VERT);
    private static volatile boolean vertPatched, fragPatched;

    private DhCompat() {
    }

    // any thread the shader sources load on. both or neither: the fragment reads what the vertex adds
    public static String patchShader(Identifier id, String source) {
        if (source == null || !id.getNamespace().equals("distanthorizons") || Polychrome.far() == null) {
            return source;
        }
        boolean vert = id.getPath().equals(VERT);
        if (!vert && !id.getPath().equals(FRAG)) {
            return source;
        }
        if (vert) {
            if (count(source, VERT_OUT) != 1 || count(source, VERT_LIGHT) != 1) {
                Polychrome.LOGGER.warn("Distant Horizons' terrain vertex shader changed; distant terrain keeps white light");
                vertPatched = false;
                return source;
            }
            String patched = source.replace(VERT_OUT, VERT_OUT + "\n#ifdef " + DEFINE + "\nlayout(location = 10) out vec2 cl_dhLight;"
                            + "\nlayout(location = 11) out vec3 cl_dhLocal;\nlayout(location = 12) flat out ivec3 cl_dhBase;\n#endif")
                    .replace(VERT_LIGHT, VERT_LIGHT + "\n#ifdef " + DEFINE + "\n    cl_dhLight = vec2(skyLight, blockLight);\n    cl_dhLocal = vPosition;"
                            + "\n    cl_dhBase = uModelOffset;\n#endif");
            vertPatched = compiles(id, ShaderType.VERTEX, patched);
            return vertPatched ? patched : source;
        }
        String code = snippet();
        if (code == null || !source.startsWith(FRAG_VERSION) || count(source, FRAG_OUT) != 1 || count(source, FRAG_START) != 1) {
            Polychrome.LOGGER.warn("Distant Horizons' terrain fragment shader changed; distant terrain keeps white light");
            fragPatched = false;
            return source;
        }
        String patched = source
                .replace(FRAG_OUT, FRAG_OUT + "\n#ifdef " + DEFINE + "\nlayout(location = 10) in vec2 cl_dhLight;\nlayout(location = 11) in vec3 cl_dhLocal;"
                        + "\nlayout(location = 12) flat in ivec3 cl_dhBase;\nuniform sampler2D uLightMap;\n" + code + "\n#endif")
                .replace(FRAG_START, FRAG_START + "\n#ifdef " + DEFINE
                        + "\n    fragColor.rgb *= cl_dhTint(uLightMap, cl_dhLight, cl_dhBase, cl_dhLocal, vNormalIndex);\n#endif");
        fragPatched = compiles(id, ShaderType.FRAGMENT, patched);
        if (fragPatched) {
            Polychrome.LOGGER.info("Colored Distant Horizons' terrain shader");
        }
        return fragPatched ? patched : source;
    }

    // compiled with the game's own compiler (shaderc, both backends) with DEFINE on before DH gets it: a broken patch must
    // never stop DH drawing (it turns its renderer off), it gets its own shader back instead
    private static boolean compiles(Identifier id, ShaderType type, String source) {
        ShaderDefines defines = ShaderDefines.builder().define(DEFINE).build();
        ShaderSource none = new ShaderSource() {
            @Override
            public String getShader(Identifier shader, ShaderType shaderType) {
                return null;
            }

            @Override
            public ShaderSource.CachedIncludeSource getInclude(Identifier include) {
                return null;
            }

            @Override
            public void close() {
            }
        };
        try (GlslCompiler compiler = new GlslCompiler(false, false); SpvModule module = compiler.compileToSpv(id.toString(), source, type, defines, none)) {
            return module != null;
        } catch (Exception | LinkageError e) {
            Polychrome.LOGGER.warn("Polychrome's Distant Horizons {} shader did not compile, distant terrain keeps white light: {}", type, e.getMessage());
            return false;
        }
    }

    // diagnostics
    public static boolean isShaderPatched() {
        return vertPatched && fragPatched;
    }

    private static @Nullable String snippet() {
        if (snippet == null) {
            try (InputStream in = DhCompat.class.getResourceAsStream("/assets/polychrome/shaders/dh/far_colors.glsl")) {
                if (in == null) {
                    throw new IOException("missing");
                }
                snippet = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                Polychrome.LOGGER.error("Could not read the distant terrain shader code", e);
                return null;
            }
        }
        return snippet;
    }

    private static int count(String source, String part) {
        int n = 0;
        for (int i = source.indexOf(part); i >= 0; i = source.indexOf(part, i + 1)) {
            n++;
        }
        return n;
    }
}
