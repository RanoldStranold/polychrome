package net.ranold.polychrome;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

// config/polychrome.properties. sodium's general page and the mod menu screen both go through here so
// they stay in sync. the file's other settings are read by Options
public final class Settings {

    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("polychrome.properties");

    private Settings() {
    }

    static boolean loadEnabled() {
        if (!Files.exists(FILE)) {
            return true;
        }
        Properties props = new Properties();
        try (Reader reader = Files.newBufferedReader(FILE)) {
            props.load(reader);
        } catch (IOException e) {
            Polychrome.LOGGER.warn("Could not read {}: {}", FILE, e.getMessage());
        }
        return !"false".equals(props.getProperty("enabled"));
    }

    public static boolean enabled() {
        return Polychrome.tintEnabled();
    }

    // only the enabled line changes, the player's other lines and notes stay
    public static void setEnabled(boolean enabled) {
        Polychrome.setTintEnabled(enabled);
        try {
            List<String> lines = Files.exists(FILE) ? new ArrayList<>(Files.readAllLines(FILE)) : new ArrayList<>();
            String line = "enabled=" + enabled;
            int at = -1;
            for (int i = 0; i < lines.size() && at < 0; i++) {
                if (lines.get(i).trim().startsWith("enabled")) {
                    at = i;
                }
            }
            if (at >= 0) {
                lines.set(at, line);
            } else {
                lines.add(line);
            }
            Files.createDirectories(FILE.getParent());
            Files.write(FILE, lines);
        } catch (IOException e) {
            Polychrome.LOGGER.warn("Could not save {}: {}", FILE, e.getMessage());
        }
    }
}
