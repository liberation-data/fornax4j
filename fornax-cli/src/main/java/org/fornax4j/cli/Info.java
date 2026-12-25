package org.fornax4j.cli;

import org.fornax4j.HfCache;
import org.fornax4j.NativeLibrary;
import org.fornax4j.hub.HubToken;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.llama.Devices;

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

    /**
     * What {@code fornax info} says, its cache said to come from {@code cacheWhy} ({@link CliCache#why}), and its token
     * from {@code tokenFile}, the shared model cache's ({@link CliCache#tokenFile}), or null for the environment's.
     */
    static int run(FornaxHub hub, String cacheWhy, Path tokenFile, PrintStream out) {
        return run(hub, cacheWhy, tokenFile, ModelFolders.ENV, out);
    }

    /** {@link #run(FornaxHub, String, Path, PrintStream)}, its model folders said to come from {@code foldersWhy}. */
    static int run(FornaxHub hub, String cacheWhy, Path tokenFile, String foldersWhy, PrintStream out) {
        return run(hub, cacheWhy, tokenFile, foldersWhy, null, out);
    }

    /**
     * {@link #run(FornaxHub, String, Path, String, PrintStream)}, and {@code note}, a user's shared-server config that
     * isn't read ({@link CliCache#note}), on a line of its own after the cache's; null for none.
     */
    static int run(FornaxHub hub, String cacheWhy, Path tokenFile, String foldersWhy, String note, PrintStream out) {
        return run(hub, cacheWhy, tokenFile, foldersWhy, note, null, out);
    }

    /**
     * {@link #run(FornaxHub, String, Path, String, String, PrintStream)}, the Hub's address and offline setting said to
     * come from {@code hubWhy}, the shared server's config ({@link CliCache#hubWhy}); null for the environment's.
     */
    static int run(FornaxHub hub, String cacheWhy, Path tokenFile, String foldersWhy, String note, String hubWhy,
            PrintStream out) {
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
        out.println("Cache     " + root + " (" + cacheWhy + ")"
                + (Files.isDirectory(root) ? ": " + repos.size() + " repos, " + Fmt.bytes(bytes) : ": doesn't exist yet"));
        String folders = foldersLine(hub, foldersWhy);
        if (folders != null) out.println(folders);
        if (note != null) out.println(configLine(note));
        out.println(hubLine(hub, hubWhy) + ", token " + tokenWords(hub, tokenFile));
        return 0;
    }

    /**
     * The Hub line's start: the hub's address, which one that isn't usable says so without repeating (it may hold a
     * password), {@code offline} when it asks the Hub nothing, and where they came from ({@code hubWhy}), when a
     * config set them.
     */
    static String hubLine(FornaxHub hub, String hubWhy) {
        String endpoint;
        try { endpoint = hub.endpoint().toString(); }
        catch (IllegalArgumentException e) { endpoint = "unusable: " + e.getMessage() + " (models on disk still work)"; }
        return "Hub       " + endpoint + (hub.offline() ? ", offline" : "") + (hubWhy != null ? " (" + hubWhy + ")" : "");
    }

    /** The Config line: a user's shared-server config that isn't read, and why ({@link CliCache#note}). */
    static String configLine(String note) { return "Config    " + note; }

    /** The Folders line: the hub's model folders and where they came from ({@code foldersWhy}); null for none. */
    static String foldersLine(FornaxHub hub, String foldersWhy) {
        return hub.modelFolders().dirs().isEmpty() ? null : "Folders   " + hub.modelFolders().dirs() + " (" + foldersWhy + ")";
    }

    /**
     * What the Hub line says of the token: for the shared model cache ({@code tokenFile} not null), whether its token
     * file has one, which is all it reads; else whether {@code HF_TOKEN} or {@code hf auth login}'s file does.
     */
    static String tokenWords(FornaxHub hub, Path tokenFile) {
        if (tokenFile != null) return hub.sendsToken() ? "set (" + tokenFile + ")"
                : "not set (" + tokenFile + ": HF_HOME=" + tokenFile.getParent() + " hf auth login)";
        return HubToken.find().isPresent() ? "set (HF_TOKEN or " + HubToken.tokenFile() + ")"
                : "not set (HF_TOKEN, or `hf auth login`)";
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

    static String names() { return LIBRARIES.stream().map(l -> l[0]).collect(Collectors.joining(", ")); }
}
