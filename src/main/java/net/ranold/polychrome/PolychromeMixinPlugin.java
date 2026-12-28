package net.ranold.polychrome;

import net.fabricmc.loader.api.FabricLoader;
import net.ranold.polychrome.gpu.MeshSync;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

// voxy and sodium mixins only get added when that mod is installed, otherwise mixin logs "Error loading class" for each.
// the vanilla mesh sync mixins only without sodium (sodium replaces that renderer)
public final class PolychromeMixinPlugin implements IMixinConfigPlugin {

    // disabled=true (config file or -D): no mixins, no entrypoint work, as if not installed (benchmark "off")
    public static final boolean DISABLED = Options.flag("disabled");

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return !DISABLED;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        List<String> mixins = new ArrayList<>();
        if (DISABLED) {
            return mixins;
        }
        if (FabricLoader.getInstance().isModLoaded("voxy")) {
            mixins.addAll(List.of("MixinVoxyAutoIngest", "MixinVoxyRawIngest", "MixinVoxyRenderer", "MixinVoxyShaderLoader"));
        }
        if (FabricLoader.getInstance().isModLoaded("sodium")) {
            mixins.addAll(List.of("MixinSodiumConfigBuilder", "MixinSodiumFluidRenderer"));
            boolean sync = sodiumHasMeshSyncTargets();
            MeshSync.supported(sync);
            if (sync) {
                mixins.add("MixinSodiumRenderSectionManager");
            }
            if (sodiumHasChunkGateTargets()) {
                mixins.add("MixinSodiumChunkGate");
            }
        } else if (!Boolean.getBoolean("polychrome.meshSyncOff")) {
            // vanilla renderer: same sync, stamps in nanos
            MeshSync.staleSpan(20_000_000_000L);
            mixins.addAll(List.of("MixinSectionUpdateTracker", "MixinRenderSection", "MixinSectionOcclusionGraph"));
        } else {
            MeshSync.supported(false);
        }
        if (FabricLoader.getInstance().isModLoaded("distanthorizons")) {
            mixins.add("MixinDhLodDataBuilder");
        }
        if (FabricLoader.getInstance().isModLoaded("nvidium")) {
            mixins.addAll(List.of("MixinNvidiumShaderLoader", "MixinNvidiumShader"));
        }
        return mixins;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        // require = 0 hooks: see which ones sodium still had a place for
        if (mixinClassName.endsWith(".MixinSodiumRenderSectionManager")) {
            MeshSync.hooked(calls(targetClass, "polychrome$rebuildRequested"), calls(targetClass, "polychrome$meshLanded"));
        } else if (mixinClassName.endsWith(".MixinSectionUpdateTracker")) {
            MeshSync.hooked(calls(targetClass, "polychrome$rebuildRequested"), false);
        } else if (mixinClassName.endsWith(".MixinRenderSection")) {
            MeshSync.hooked(false, calls(targetClass, "polychrome$meshLanded"));
        }
    }

    private static final String SODIUM = "net/caffeinemc/mods/sodium/client/render/chunk/";

    // exact methods MixinSodiumRenderSectionManager hooks and calls, tested on sodium 0.9.3. read from the class
    // file, not loaded: a loaded target could not take its mixin anymore. -Dpolychrome.meshSyncOff=true acts
    // like an unsupported sodium (warning test)
    private static boolean sodiumHasMeshSyncTargets() {
        if (Boolean.getBoolean("polychrome.meshSyncOff")) {
            return false;
        }
        ClassLoader loader = PolychromeMixinPlugin.class.getClassLoader();
        String manager = SODIUM + "RenderSectionManager", section = SODIUM + "RenderSection";
        return hasMethod(loader, manager, "scheduleRebuild", "(IIIZ)V")
                && hasMethod(loader, manager, "upgradePendingUpdate", "(L" + section + ";I)Z")
                && hasMethod(loader, manager, "updateWithResult", "(Lnet/caffeinemc/mods/sodium/client/render/viewport/Viewport;L"
                        + section + ";L" + SODIUM + "compile/ChunkBuildOutput;Ljava/util/List;)I")
                && hasMethod(loader, manager, "getFrame", "()I")
                && hasMethod(loader, section, "getChunkX", "()I")
                && hasMethod(loader, section, "getChunkY", "()I")
                && hasMethod(loader, section, "getChunkZ", "()I")
                && hasField(loader, SODIUM + "compile/BuilderTaskOutput", "submitTime", "I");
    }

    // all or none, see MixinSodiumChunkGate
    private static boolean sodiumHasChunkGateTargets() {
        ClassLoader loader = PolychromeMixinPlugin.class.getClassLoader();
        String manager = SODIUM + "RenderSectionManager";
        return hasMethod(loader, manager, "onChunkAdded", "(II)V")
                && hasMethod(loader, manager, "onChunkRemoved", "(II)V")
                && hasMethod(loader, manager, "beforeSectionUpdates", "()V");
    }

    private static @Nullable ClassNode read(ClassLoader loader, String owner) {
        try (InputStream stream = loader.getResourceAsStream(owner + ".class")) {
            if (stream == null) {
                return null;
            }
            ClassNode node = new ClassNode();
            new ClassReader(stream).accept(node, ClassReader.SKIP_CODE);
            return node;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean hasMethod(ClassLoader loader, String owner, String name, String descriptor) {
        ClassNode node = read(loader, owner);
        return node != null && node.methods.stream().anyMatch(m -> m.name.equals(name) && m.desc.equals(descriptor));
    }

    private static boolean hasField(ClassLoader loader, String owner, String name, String descriptor) {
        ClassNode node = read(loader, owner);
        return node != null && node.fields.stream().anyMatch(f -> f.name.equals(name) && f.desc.equals(descriptor));
    }

    private static boolean calls(ClassNode target, String handler) {
        for (MethodNode method : target.methods) {
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && call.name.endsWith(handler)) {
                    return true;
                }
            }
        }
        return false;
    }
}
