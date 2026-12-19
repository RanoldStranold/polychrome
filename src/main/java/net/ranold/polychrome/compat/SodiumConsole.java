package net.ranold.polychrome.compat;

// sodium's on-screen message box (top right). internal, not API, so reflection: false = moved, use a fallback
public final class SodiumConsole {

    private SodiumConsole() {
    }

    public static boolean warn(String message, double seconds) {
        try {
            Class<?> console = Class.forName("net.caffeinemc.mods.sodium.client.console.Console");
            Class<?> sink = Class.forName("net.caffeinemc.mods.sodium.client.console.ConsoleSink");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object warn = Enum.valueOf((Class) Class.forName("net.caffeinemc.mods.sodium.client.console.message.MessageLevel"), "WARN");
            Object instance = console.getMethod("instance").invoke(null);
            sink.getMethod("logMessage", warn.getClass(), String.class, boolean.class, double.class)
                    .invoke(instance, warn, message, false, seconds);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
