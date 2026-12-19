package net.ranold.polychrome.compat;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.gpu.MeshSync;

// tells the player when light sync with sodium is off: sodium's console, else chat on world join. once a game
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
        if (!MeshSync.supported()) {
            NeoForge.EVENT_BUS.addListener(ScreenEvent.Init.Post.class, event -> {
                if (event.getScreen() instanceof TitleScreen && !warned) {
                    warn();
                }
            });
        }
    }

    // world join: also catches hooks that did not apply or broke while running
    public static void worldJoined() {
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

    private static void warn() {
        warned = true;
        String version = ModList.get().getModContainerById("sodium")
                .map(mod -> mod.getModInfo().getVersion().toString()).orElse("?");
        text = I18n.get("polychrome.warning.mesh_sync", version);
        Polychrome.LOGGER.warn("{} ({})", text, MeshSync.state());
        if (SodiumConsole.warn(text, 20.0)) {
            shownIn = "sodium console";
        } else {
            chatPending = true;
        }
    }
}
