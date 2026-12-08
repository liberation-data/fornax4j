package org.liberationdata.fornax.cli;

import org.liberationdata.fornax.hub.RepoIndex;
import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.NativeLibrary;
import org.liberationdata.fornax.hub.HubToken;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.llama.Devices;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * {@code fornax info}: where Fornax looks for its native libraries and models, and the devices models would run on. Loads
 * no model: the devices are listed through the engine library ({@link Devices#list}), which starts ggml's backends.
 */
final class Info {
    static final String USAGE = """
            usage: fornax info

            Shows the Java runtime, which native libraries Fornax finds, the devices models would run on (each
            with its backend, driver and memory), and the Hugging Face cache it reads and writes. No model is
            loaded.""";

    /** The engines, by the native library name each module loads. */
    static final List<String[]> LIBRARIES = List.of(
            new String[]{"fornax_llama", "llama.cpp (fornax chat and see)"},
            new String[]{"stable-diffusion", "stable-diffusion.cpp (fornax image)"},
            new String[]{"fornax_acestep", "acestep.cpp (fornax song, ACE-Step)"},
            new String[]{"fornax_yue2", "yue2.cpp (fornax song, YuE2)"},
            new String[]{"fornax_tts", "llama.cpp text to speech (fornax speak)"},
            new String[]{"fornax_whisper", "whisper.cpp (fornax transcribe)"},
            new String[]{"fornax_demucs", "stems.cpp (fornax server's /v1/audio/stems)"});

    static int run(FornaxHub hub, PrintStream out) {
        String v = Info.class.getPackage().getImplementationVersion();
        out.println("Fornax      " + (v == null ? "(development build)" : v));
        out.println("Java      " + System.getProperty("java.runtime.version") + " (" + System.getProperty("java.vendor")
                + ") " + System.getProperty("java.home"));
        out.println("Platform  " + System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        List<String> dirs = NativeLibrary.searchDirs();
        List<String> jars = nativesJars();
        out.println("Natives   searched " + (dirs.isEmpty() ? "(no fornax.library.path or FORNAX_LIBRARY_PATH)" : String.join(", ", dirs))
                + ", then " + (jars.isEmpty() ? "a fornax-natives jar (none on the classpath)" : String.join(", ", jars)));
        String backend = null;
        int found = 0;
        for (String[] lib : LIBRARIES) {
            Optional<Path> p;
            try { p = NativeLibrary.locate(lib[0]); } catch (UnsatisfiedLinkError e) {   // a relative path: what to do about it
                out.println("  " + e.getMessage());
                break;
            }
            if (p.isPresent() && Files.isRegularFile(p.get())) {
                found++;
                if (backend == null) backend = backend(p.get());
                out.printf("  %-18s %s (%s)%n", lib[0], p.get(), Fmt.bytes(p.get().toFile().length()));
            } else {
                out.printf("  %-18s %s: %s%n", lib[0], jars.isEmpty() ? "not found in those folders" : "from the natives jar", lib[1]);
            }
        }
        if (backend == null && !jars.isEmpty()) backend = jars.get(0).replaceAll(".*fornax-natives-[^-]+-[^-]+-([^-]+)-.*", "$1");
        String fallback = backend != null ? backend : found == 0 ? "unknown (no libraries found)" : "unknown";
        out.println("Backend   " + backend(fallback, found == 0 && jars.isEmpty() ? null : Devices::list)
                + (found == 0 && jars.isEmpty() ? "\n          build them with native/build.sh, then set FORNAX_LIBRARY_PATH (or -Dfornax.library.path)" : ""));
        Path root = hub.cacheRoot();
        List<String> repos = HfCache.repos(root);
        long bytes = repos.stream().flatMap(r -> HfCache.files(root, r).values().stream()).mapToLong(p -> p.toFile().length()).sum();
        out.println("Cache     " + root + " (" + source() + ")"
                + (Files.isDirectory(root) ? ": " + repos.size() + " repos, " + Fmt.bytes(bytes) : ": doesn't exist yet"));
        if (!hub.modelFolders().dirs().isEmpty()) out.println("Folders   " + hub.modelFolders().dirs() + " (FORNAX_MODEL_DIRS)");
        String endpoint;   // one that isn't usable is said so, never repeated: it may hold a password
        try { endpoint = RepoIndex.endpoint().toString(); }
        catch (IllegalArgumentException e) { endpoint = "unusable: " + e.getMessage() + " (models on disk still work)"; }
        out.println("Hub       " + endpoint + ", token " + (HubToken.find().isPresent()
                ? "set (HF_TOKEN or " + HubToken.tokenFile() + ")" : "not set (HF_TOKEN, or `hf auth login`)"));
        return 0;
    }

    /**
     * What the Backend line says: the devices {@code devices} lists, one label a line, or {@code fallback} (the backend
     * told from a folder or jar name) when there are no libraries to list them with ({@code devices} null), or with why
     * the listing failed.
     */
    static String backend(String fallback, Supplier<List<Devices.Device>> devices) {
        if (devices == null) return fallback;
        List<Devices.Device> list;
        try { list = devices.get(); }
        catch (RuntimeException e) { return fallback + "\n          its devices can't be listed: " + e.getMessage(); }
        if (list.isEmpty()) return fallback;
        return list.stream().map(Devices.Device::label).collect(Collectors.joining("\n          "));
    }

    /** The fornax-natives jars on the classpath, by file name (the launcher's lib folder has the platform's). */
    static List<String> nativesJars() { return nativesJars(System.getProperty("java.class.path", "")); }

    /**
     * The fornax-natives jars on this classpath. Jars only: JBang puts the org.fornax4j:fornax-natives POM itself on the
     * classpath too (its profiles are how the platform's jar was picked), and that is no natives jar.
     */
    static List<String> nativesJars(String classpath) {
        return Arrays.stream(classpath.split(java.io.File.pathSeparator))
                .map(e -> Path.of(e).getFileName()).filter(n -> n != null && n.toString().startsWith("fornax-natives-")
                        && n.toString().endsWith(".jar"))
                .map(Path::toString).toList();
    }

    /** The backend from the library folder name native/build.sh writes: build/native/&lt;os&gt;-&lt;arch&gt;-&lt;backend&gt;. */
    static String backend(Path library) {
        Path dir = library.toAbsolutePath().getParent();
        if (dir == null) return null;
        String name = dir.getFileName().toString();
        String[] parts = name.split("-");
        return parts.length >= 3 ? parts[parts.length - 1] + " (from the folder name " + name + ")" : null;
    }

    private static String source() {
        String hub = System.getenv("HF_HUB_CACHE");
        if (hub != null && !hub.isBlank()) return "HF_HUB_CACHE";
        String home = System.getenv("HF_HOME");
        if (home != null && !home.isBlank()) return "HF_HOME/hub";
        return "default";
    }

    static String names() { return LIBRARIES.stream().map(l -> l[0]).collect(Collectors.joining(", ")); }
}
