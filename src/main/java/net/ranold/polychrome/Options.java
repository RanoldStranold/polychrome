package net.ranold.polychrome;

import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

// config/polychrome.properties, read once at startup. a -Dpolychrome.<key> launch flag wins over the file (test scripts).
// no minecraft types: the mixin plugin reads it before the game loads
public final class Options {

    private static final String NAME = "polychrome.properties";
    private static final List<String> NOTES = List.of(
            "",
            "# Settings below need a game restart. Remove the # in front of a line to use it.",
            "",
            "# How wide colors blend into each other.",
            "# Options: narrow, medium, or full",
            "#blend=full",
            "",
            "# true = the mod does nothing at all, as if it were not installed (for comparing performance).",
            "#disabled=false");

    private static Properties props;

    private Options() {
    }

    public static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve(NAME);
    }

    public static synchronized String get(String key) {
        String flag = System.getProperty("polychrome." + key);
        if (flag != null) {
            return flag.trim();
        }
        if (props == null) {
            props = load();
        }
        String value = props.getProperty(key);
        return value == null ? null : value.trim();
    }

    public static boolean flag(String key) {
        return "true".equalsIgnoreCase(get(key));
    }

    // no file or not in the game (unit tests, where touching FabricLoader starts its logging): empty
    private static Properties load() {
        Properties out = new Properties();
        if (!Options.class.getClassLoader().getClass().getName().contains("Knot")) {
            return out;
        }
        Path file;
        try {
            file = file();
        } catch (Throwable e) {
            return out;
        }
        try {
            addNotes(file);
            if (Files.exists(file)) {
                try (Reader reader = Files.newBufferedReader(file)) {
                    out.load(reader);
                }
            }
        } catch (IOException e) {
            LoggerFactory.getLogger("polychrome").warn("Could not read {}: {}", file, e.getMessage());
        }
        return out;
    }

    // adds the notes to a file with no blend line, so players can see what there is to set
    private static void addNotes(Path file) throws IOException {
        List<String> lines = Files.exists(file) ? new ArrayList<>(Files.readAllLines(file)) : new ArrayList<>();
        if (lines.stream().anyMatch(line -> line.contains("blend="))) {
            return;
        }
        if (lines.isEmpty()) {
            lines.add("# Polychrome settings");
            lines.add("");
            lines.add("# Colored light on or off (also in Sodium's video settings and Mod Menu).");
            lines.add("enabled=true");
        }
        lines.addAll(NOTES);
        Files.createDirectories(file.getParent());
        Files.write(file, lines);
    }
}
