package net.ranold.polychrome.compat;

import com.seibel.distanthorizons.api.methods.events.DhApiEventRegister;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeRenderPassEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiEventParam;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.far.FarColors;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

// distant horizons LODs (its own OpenGL renderer on 1.21.1): its terrain shaders get the far color lookup per pixel,
// the table is bound before each terrain pass. only loaded with distant horizons
public final class DhCompat {

    private static final String VERT = "assets/distanthorizons/shaders/terrain/gl/vert.vert";
    private static final String FRAG = "assets/distanthorizons/shaders/terrain/gl/frag.frag";

    // checked against dh 3.4.1 and 3.5.0. GLSL names are swapped there: "skyLight" is the block light (lightmap U)
    private static final String VERT_OUT = "out float vertexYPos;";
    private static final String VERT_LIGHT = "float blockLight = (mod(float(lights), 16.0)+0.5) / 16.0;";
    // EDhApiBlockMaterial.LAVA: counts as block light 0 for the tint, it keeps its own look like near terrain
    private static final int LAVA = 6;
    // where its block material is: 3.5.0 reads whole vertices from a texture (terrain_decode.glsl), before it was an attribute
    private static final String DECODED = "DhVertex vertex = ";
    private static final String MATERIAL_DECODED = "vertex.material", MATERIAL_ATTRIBUTE = "irisData.x";
    private static final String FRAG_VERSION = "#version 330";
    private static final String FRAG_OUT = "out vec4 fragColor;";
    private static final String FRAG_START = "fragColor = vertexColor;";

    private static @Nullable String snippet;
    private static volatile boolean vertPatched, fragPatched;
    // per DH program: CL_DhCamera, CL_DhFraction locations, null = not patched
    private static final Int2ObjectOpenHashMap<int[]> locations = new Int2ObjectOpenHashMap<>();

    private DhCompat() {
    }

    public static void register() {
        DhApiEventRegister.on(DhApiBeforeRenderPassEvent.class, new DhApiBeforeRenderPassEvent() {
            @Override
            public void beforeRender(DhApiEventParam<DhApiRenderParam> event) {
                beforeTerrainPass();
            }
        });
    }

    // GlShader.loadFile, any thread DH loads on
    public static String patchShader(String path, String source) {
        if (source == null || Polychrome.far() == null) {
            return source;
        }
        if (path.equals(VERT)) {
            if (count(source, VERT_OUT) != 1 || count(source, VERT_LIGHT) != 1) {
                Polychrome.LOGGER.warn("Distant Horizons' terrain vertex shader changed; distant terrain keeps white light");
                return source;
            }
            String material = source.contains(DECODED) ? MATERIAL_DECODED : MATERIAL_ATTRIBUTE;
            String patched = source.replace(VERT_OUT, VERT_OUT + "\nout vec2 cl_dhLight;\nout vec3 cl_dhPos;")
                    .replace(VERT_LIGHT, VERT_LIGHT + "\n    cl_dhLight = vec2(" + material + " == " + LAVA + "u ? 0.0 : skyLight, blockLight);\n    cl_dhPos = vertexWorldPos;");
            vertPatched = compiles(GL20C.GL_VERTEX_SHADER, patched, "vertex");
            return vertPatched ? patched : source;
        }
        if (path.equals(FRAG)) {
            String code = snippet();
            if (!vertPatched) {
                return source;
            }
            if (code == null || !source.startsWith(FRAG_VERSION) || count(source, FRAG_OUT) != 1 || count(source, FRAG_START) != 1) {
                Polychrome.LOGGER.warn("Distant Horizons' terrain fragment shader changed; distant terrain keeps white light");
                return source;
            }
            int lineEnd = source.indexOf('\n');
            String patched = source.substring(0, lineEnd + 1)
                    + "#extension GL_ARB_shader_storage_buffer_object : require\n#extension GL_ARB_shading_language_420pack : require\n"
                    + source.substring(lineEnd + 1)
                    .replace(FRAG_OUT, FRAG_OUT + "\nin vec2 cl_dhLight;\nin vec3 cl_dhPos;\nuniform sampler2D uLightMap;\n" + code)
                    .replace(FRAG_START, FRAG_START + "\n    fragColor.rgb *= cl_dhTint(uLightMap, cl_dhLight, cl_dhPos, vNormalIndex);");
            fragPatched = compiles(GL20C.GL_FRAGMENT_SHADER, patched, "fragment");
            synchronized (locations) {
                locations.clear();
            }
            if (fragPatched) {
                Polychrome.LOGGER.info("Colored Distant Horizons' terrain shader");
            }
            return fragPatched ? patched : source;
        }
        return source;
    }

    // test compile first: a broken patch must never stop DH drawing, it gets its own shader back instead
    private static boolean compiles(int type, String source, String stage) {
        if (!RenderSystem.isOnRenderThread()) {
            Polychrome.LOGGER.warn("Distant Horizons loaded its {} shader off the render thread; distant terrain keeps white light", stage);
            return false;
        }
        int shader = GL20C.glCreateShader(type);
        try {
            GL20C.glShaderSource(shader, source);
            GL20C.glCompileShader(shader);
            if (GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) == GL11C.GL_TRUE) {
                return true;
            }
            Polychrome.LOGGER.warn("Polychrome's Distant Horizons {} shader did not compile, distant terrain keeps white light: {}", stage,
                    GL20C.glGetShaderInfoLog(shader).trim());
            return false;
        } finally {
            GL20C.glDeleteShader(shader);
        }
    }

    // render thread: DH's terrain program is bound and its own uniforms are set
    private static void beforeTerrainPass() {
        FarColors far = Polychrome.far();
        if (far == null || !fragPatched) {
            return;
        }
        int program = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        int[] at;
        synchronized (locations) {
            at = locations.computeIfAbsent(program, p -> {
                int camera = GL20C.glGetUniformLocation(p, "CL_DhCamera");
                return camera < 0 ? null : new int[]{camera, GL20C.glGetUniformLocation(p, "CL_DhFraction")};
            });
        }
        if (at == null) {
            return;
        }
        far.bind();
        Vec3 camera = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        int bx = (int) Math.floor(camera.x), by = (int) Math.floor(camera.y), bz = (int) Math.floor(camera.z);
        GL20C.glUniform3i(at[0], bx, by, bz);
        GL20C.glUniform3f(at[1], (float) (camera.x - bx), (float) (camera.y - by), (float) (camera.z - bz));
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
