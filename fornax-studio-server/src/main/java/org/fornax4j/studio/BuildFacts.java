package org.fornax4j.studio;

import org.fornax4j.NativeLibrary;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.InvalidPathException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Predicate;

/**
 * What this backend is built from, for the About window ({@code GET /api/health}): Fornax4j's commit and each engine's
 * upstream version with the Fornax4j patches on it; and Fornax4j's version, the one the shared server is checked
 * against ({@link Placement#shared}), as this jar's manifest doesn't say it. Fixed when the jar is built:
 * build.gradle's {@code aboutFacts} writes {@code about.properties} from {@code native/engines.properties},
 * {@code native/patches}, git and the build's version. Null and empty when it
 * isn't there (a build that skipped it), never a guess.
 */
record BuildFacts(String commit, String version, List<Engine> engines) {

    /** An engine's source: its upstream release (or short commit), and how many Fornax4j patches apply to it. */
    record Engine(String name, String upstream, int patches) {
        /** As About shows it: {@code 22b9912 + 19 Fornax4j patches}, or the upstream alone when there are none. */
        String version() {
            return patches == 0 ? upstream : upstream + " + " + patches + " Fornax4j patch" + (patches == 1 ? "" : "es");
        }
    }

    /** The engines this server loads itself (Engines): shipped with it whatever else is. */
    static final Set<String> LOADED = Set.of("llama.cpp", "stable-diffusion.cpp", "acestep.cpp", "yue2.cpp", "whisper.cpp");

    /**
     * The library another engine is shipped as, for the fornax command the app installs: shown when it is found beside the
     * others. llama.cpp's text to speech (fornax_tts) is llama.cpp, with its patches, so it is no other row.
     */
    static final Map<String, String> ALSO_SHIPPED = Map.of("stems.cpp", "fornax_demucs");

    static final String RESOURCE = "about.properties";

    /** This jar's facts. */
    static BuildFacts read() {
        try (InputStream in = BuildFacts.class.getResourceAsStream(RESOURCE)) {
            if (in == null) return new BuildFacts(null, null, List.of());
            var p = new Properties();
            p.load(in);
            return of(p);
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("[fornax-studio] WARN: " + RESOURCE + " can't be read, so About can't say what this is built from: " + e);
            return new BuildFacts(null, null, List.of());
        }
    }

    /** The facts {@code about.properties} holds; an engine without an upstream is left out. */
    static BuildFacts of(Properties p) {
        var engines = new ArrayList<Engine>();
        for (String name : p.getProperty("engines", "").split(",")) {
            String upstream = blankAsNull(p.getProperty(name + ".upstream"));
            if (name.isBlank() || upstream == null) continue;
            engines.add(new Engine(name, upstream, Integer.parseInt(p.getProperty(name + ".patches", "0").strip())));
        }
        return new BuildFacts(blankAsNull(p.getProperty("fornax.commit")), blankAsNull(p.getProperty("fornax.version")),
                List.copyOf(engines));
    }

    /** The engines shipped: those this server loads, and another when {@code found} finds its library. */
    List<Engine> shipped(Predicate<String> found) {
        return engines.stream().filter(e -> LOADED.contains(e.name())
                || (ALSO_SHIPPED.containsKey(e.name()) && found.test(ALSO_SHIPPED.get(e.name())))).toList();
    }

    /** Whether Fornax's own settings find the library (as {@link NativeLibrary#locate}); a setting it refuses finds nothing. */
    static boolean located(String library) {
        try {
            return NativeLibrary.locate(library).isPresent();
        } catch (UnsatisfiedLinkError | InvalidPathException e) {
            return false;   // a relative path, which loading refuses too
        }
    }

    private static String blankAsNull(String s) { return s == null || s.isBlank() ? null : s.strip(); }
}
