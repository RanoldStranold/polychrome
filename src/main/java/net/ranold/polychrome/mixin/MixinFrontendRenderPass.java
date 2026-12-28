package net.ranold.polychrome.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import net.minecraft.client.Minecraft;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.far.FarColors;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// bind the light volume wherever a lightmap gets bound. passes ignore names their pipeline doesnt
// declare, so it's harmless on pipelines without the polychrome define and catches other mods' passes too. hooks the private
// method every texture bind goes through: some mods bind there directly and skip the public one
@Mixin(FrontendRenderPass.class)
public abstract class MixinFrontendRenderPass {

    @Inject(method = "setUniform(Ljava/lang/String;Ljava/lang/Object;)V", at = @At("HEAD"))
    private void polychrome$bindVolume(String name, Object value, CallbackInfo ci) {
        if (!(value instanceof TextureViewAndSampler bound)) {
            return;
        }
        GpuTextureView view = bound.view();
        if (view != null && name.equals("uLightMap")) {
            // distant horizons' terrain: its lightmap is called that
            FarColors far = Polychrome.far();
            if (far != null) {
                far.bind((RenderPass) this);
            }
            return;
        }
        if (view == null || !(name.equals("Sampler2") || name.equals("u_LightTex"))) {
            return;
        }
        boolean world = view == Minecraft.getInstance().gameRenderer.levelLightmap();
        Polychrome.volume().bind((RenderPass) this, world);
    }
}
