package net.ranold.polychrome.compat;

import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.gpu.MeshSync;

// tells the player when light sync with the renderer is off: sodium's console, else chat on world join. once a game
public final class SyncWarning {

    private static boolean warned;
    private static boolean chatPending;
    // tests: what was shown and where
    public static String text = "";
    public static String shownIn = "";

    private SyncWarning() {
    }

    // mod init: an unsupported sodium is known before the first title screen
    public static void register() {
        if (!MeshSync.supported() && FabricLoader.getInstance().isModLoaded("sodium")) {
            ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
                if (screen instanceof TitleScreen && !warned) {
                    warn();
                }
            });
        }
    }

    // world join: also catches hooks that did not apply or broke while running
    public static void worldJoined() {
        if (!FabricLoader.getInstance().isModLoaded("sodium")) {
            // vanilla hooks apply when these load, which may be after the join
            load(net.minecraft.client.SectionUpdateTracker.class);
            load(net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection.class);
        }
        if (!warned && !MeshSync.active()) {
            warn();
        }
        Minecraft client = Minecraft.getInstance();
        if (chatPending && client.player != null) {
            chatPending = false;
            shownIn = "chat";
            client.player.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.YELLOW));
        }
    }

    private static void load(Class<?> type) {
        type.getName();
    }

    private static void warn() {
        warned = true;
        if (FabricLoader.getInstance().isModLoaded("sodium")) {
            String version = FabricLoader.getInstance().getModContainer("sodium")
                    .map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse("?");
            text = I18n.get("polychrome.warning.mesh_sync", version);
        } else {
            text = I18n.get("polychrome.warning.mesh_sync_vanilla");
        }
        Polychrome.LOGGER.warn("{} ({})", text, MeshSync.state());
        if (SodiumConsole.warn(text, 20.0)) {
            shownIn = "sodium console";
        } else {
            chatPending = true;
        }
    }
}
