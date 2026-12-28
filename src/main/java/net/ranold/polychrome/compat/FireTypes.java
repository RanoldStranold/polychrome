package net.ranold.polychrome.compat;

import it.crystalnest.prometheus.api.Fire;
import it.crystalnest.prometheus.api.FireManager;
import it.crystalnest.prometheus.api.type.FireTyped;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.color.LightColors;

import java.util.List;

// Soul Fire'd and other mods with their own fire (Prometheus library): a burning entity gets the color of the fire it
// burns with. linked against Prometheus, only loaded when it's installed (Polychrome.FIRE_TYPES)
final class FireTypes {

    // a fire without a fire block may still have a torch or lantern (copper)
    private static final List<Fire.Component<Block, Block>> LIGHTS = List.of(Fire.Component.SOURCE_BLOCK, Fire.Component.TORCH_BLOCK, Fire.Component.LANTERN_BLOCK);
    private static boolean failed;

    private FireTypes() {
    }

    // game thread
    static int color(Entity entity) {
        if (!failed) {
            try {
                Fire fire = FireManager.getFire(((FireTyped) entity).getFireType());
                for (Fire.Component<Block, Block> light : LIGHTS) {
                    var id = fire.getComponent(light);
                    Block block = id == null ? null : BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
                    if (block != null && block.defaultBlockState().getLightEmission() > 0) {
                        return LightColors.colorOf(block.defaultBlockState());
                    }
                }
            } catch (LinkageError | RuntimeException e) {
                failed = true;
                Polychrome.LOGGER.warn("Could not read what kind of fire entities burn with; all of them get the normal fire color", e);
            }
        }
        return LightColors.colorOf(Blocks.FIRE.defaultBlockState());
    }
}
