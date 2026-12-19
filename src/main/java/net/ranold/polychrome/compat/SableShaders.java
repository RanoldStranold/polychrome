package net.ranold.polychrome.compat;

import foundry.veil.api.client.render.shader.processor.ShaderPreProcessor;
import foundry.veil.platform.VeilEventPlatform;
import io.github.ocelot.glslprocessor.api.GlslParser;
import io.github.ocelot.glslprocessor.api.GlslSyntaxException;
import io.github.ocelot.glslprocessor.api.node.GlslTree;
import io.github.ocelot.glslprocessor.lib.anarres.cpp.LexerException;
import net.minecraft.resources.ResourceLocation;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.gpu.LightVolume;

import java.io.IOException;
import java.util.Set;

// sable draws sub-level chunks with the vanilla chunk shaders even under sodium. veil (sable needs it) builds those:
// add the tint to their vertex color. only loaded with sable
public final class SableShaders implements ShaderPreProcessor {

    // vanilla chunk layers, as sable draws them
    private static final Set<String> CHUNK_SHADERS = Set.of("rendertype_solid", "rendertype_cutout_mipped", "rendertype_cutout",
            "rendertype_translucent", "rendertype_tripwire");
    private static final ResourceLocation INCLUDE = ResourceLocation.fromNamespaceAndPath("polychrome", "polychrome_ship");
    private static volatile int patched;

    public static void register() {
        VeilEventPlatform.INSTANCE.onVeilAddShaderProcessors((provider, registry) -> registry.addPreprocessor(new SableShaders(), false));
    }

    @Override
    public void modify(Context ctx, GlslTree tree) throws IOException, GlslSyntaxException, LexerException {
        if (!ctx.isVertex() || !(ctx instanceof MinecraftContext minecraft) || !CHUNK_SHADERS.contains(minecraft.shaderInstance())) {
            return;
        }
        if (tree.mainFunction().isEmpty() || tree.field("vertexColor").isEmpty() || tree.field("UV2").isEmpty()) {
            Polychrome.LOGGER.warn("Polychrome could not color sub-levels in {}: shader changed", minecraft.shaderInstance());
            return;
        }
        ctx.include(tree, INCLUDE, IncludeOverloadStrategy.SOURCE);
        tree.mainFunction().get().getBody().add(GlslParser.parseExpression("vertexColor.rgb *= cl_ship_tint(Sampler2, UV2, Position, gl_Position);"));
        patched++;
        LightVolume.programsChanged();
    }

    // tests: chunk shaders patched since start
    public static int patched() {
        return patched;
    }
}
