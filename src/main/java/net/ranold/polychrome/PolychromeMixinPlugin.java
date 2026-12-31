package net.ranold.polychrome;

import net.neoforged.fml.loading.LoadingModList;
import net.ranold.polychrome.gpu.MeshSync;
import org.jetbrains.annotations.Nullable;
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

// optional mods' mixins only get added when that mod is installed, otherwise mixin logs "Error loading class" for each.
// sodium is required in this build
public final class PolychromeMixinPlugin implements IMixinConfigPlugin {

    // disabled=true (config file or -D): no mixins, no entrypoint work, as if not installed (benchmark "off")
    public static final boolean DISABLED = Options.flag("disabled");
    public static final boolean SABLE = LoadingModList.get().getModFileById("sable") != null;
    public static final boolean VEIL = LoadingModList.get().getModFileById("veil") != null;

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
        mixins.add("MixinSodiumConfigBuilder");
        mixins.add("MixinSodiumFluidRenderer");
        boolean sync = sodiumHasMeshSyncTargets();
        MeshSync.supported(sync);
        if (sync) {
            mixins.add("MixinSodiumRenderSectionManager");
        }
        if (sodiumHasChunkGateTargets()) {
            mixins.add("MixinSodiumChunkGate");
        }
        mixins.add("MixinVanillaShaderSource");
        mixins.add("MixinGameRendererLevel");
        mixins.add("MixinShaderInstance");
        if (VEIL) {
            mixins.add("MixinVeilVanillaShaders");
        }
        if (LoadingModList.get().getModFileById("distanthorizons") != null) {
            mixins.add("MixinDhShader");
            mixins.add("MixinDhLodDataBuilder");
        }
        if (LoadingModList.get().getModFileById("acedium") != null || LoadingModList.get().getModFileById("nvidium") != null) {
            mixins.add("MixinNvidiumShaderLoader");
            mixins.add("MixinNvidiumShader");
        }
        if (SABLE) {
            mixins.add("MixinSableChunkedRenderData");
            mixins.add("MixinShipRenderSection");
            mixins.add("MixinSableSingleBlocks");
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
            MeshSync.shipHooked(calls(targetClass, "polychrome$noteFrame") ? 64 : 0);
        } else if (mixinClassName.endsWith(".MixinShipRenderSection")) {
            MeshSync.shipHooked((calls(targetClass, "polychrome$requested") ? 1 : 0) | (calls(targetClass, "polychrome$taskCreated") ? 2 : 0)
                    | (calls(targetClass, "polychrome$landed") ? 4 : 0));
        } else if (mixinClassName.endsWith(".MixinSableSingleBlocks")) {
            MeshSync.shipHooked((calls(targetClass, "polychrome$beginSingle") ? 128 : 0) | (calls(targetClass, "polychrome$endSingle") ? 256 : 0));
        } else if (mixinClassName.endsWith(".MixinShaderInstance")) {
            MeshSync.shipHooked((calls(targetClass, "polychrome$applied") ? 512 : 0) | (calls(targetClass, "polychrome$cleared") ? 1024 : 0));
        } else if (mixinClassName.endsWith(".MixinDhShader") && !calls(targetClass, "polychrome$patch")) {
            Polychrome.LOGGER.warn("Polychrome could not color Distant Horizons: its shader loader changed");
        } else if (mixinClassName.endsWith(".MixinVeilVanillaShaders") && !calls(targetClass, "polychrome$patch")) {
            Polychrome.LOGGER.warn("Polychrome could not color entities and particles under Veil: its shader compiler changed");
        } else if (mixinClassName.endsWith(".MixinSableChunkedRenderData")) {
            MeshSync.shipHooked((calls(targetClass, "polychrome$begin") ? 8 : 0) | (calls(targetClass, "polychrome$section") ? 16 : 0)
                    | (calls(targetClass, "polychrome$end") ? 32 : 0));
        }
    }

    private static final String SODIUM = "net/caffeinemc/mods/sodium/client/render/chunk/";

    // exact methods MixinSodiumRenderSectionManager hooks and calls, tested on sodium 0.8.15. read from the class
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
                && hasMethod(loader, manager, "processChunkBuildResults", "(Ljava/util/ArrayList;)Z")
                && hasMethod(loader, manager, "updateSectionInfo", "(L" + section + ";L" + SODIUM + "data/BuiltSectionInfo;)Z")
                && hasField(loader, manager, "frame", "I")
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
