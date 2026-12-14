package org.fornax4j.av;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.fornax4j.NativeLibrary;

/**
 * Where the worker finds ffmpeg's libraries and the shim, libfornax_av: in one folder, as the natives jars and
 * native/ffmpeg/build.sh both leave them.
 *
 * <ol>
 *   <li>{@code -Dfornax.ffmpeg.library.path=<folder>}: a folder of your own, holding libavutil, libswresample,
 *   libavcodec and libavformat of the major versions the shim was built against, and libfornax_av beside them (from the
 *   natives jar, or built against your ffmpeg's headers by native/ffmpeg/build.sh). This is how you relink fornax-av
 *   with your own build of ffmpeg, as the LGPL lets you (native/ffmpeg/NOTICE).</li>
 *   <li>else the {@code org.fornax4j:fornax-ffmpeg-<os>-<arch>} jar on the class path, whose libraries are listed in
 *   {@code org/fornax4j/natives/<os>-<arch>/ffmpeg.sha256}, extracted together to Fornax's cache and checked against
 *   that list ({@link NativeLibrary#bundledSet}).</li>
 * </ol>
 */
final class FfmpegNatives {
    static final String PROPERTY = "fornax.ffmpeg.library.path";
    static final String LIST = "ffmpeg.sha256";
    /** ffmpeg's libraries, each needing only those before it: the order they are loaded in, Windows' way to find them. */
    static final List<String> LIBRARIES = List.of("avutil", "swresample", "avcodec", "avformat");
    static final String SHIM = "fornax_av";

    private FfmpegNatives() {}

    /** The folder holding the libraries and the shim. */
    static Path folder() { return folder(System.getProperty(PROPERTY)); }

    /** The folder holding the libraries and the shim, for {@code -Dfornax.ffmpeg.library.path=own} (null: none given). */
    static Path folder(String own) {
        if (own != null && !own.isBlank()) {
            Path p = Path.of(own);
            if (!p.isAbsolute()) throw new UnsatisfiedLinkError("-D" + PROPERTY + " is a relative path, " + own + ": give its full path, such as " + p.toAbsolutePath());
            if (!Files.isDirectory(p)) throw new UnsatisfiedLinkError("-D" + PROPERTY + " is " + own + ", which isn't a folder");
            return p;
        }
        return NativeLibrary.bundledSet(LIST).orElseThrow(() -> new UnsatisfiedLinkError(
                "fornax-av found no ffmpeg libraries: add the org.fornax4j:fornax-ffmpeg-" + platform() + " jar (Maven picks it through "
                        + "org.fornax4j:fornax-ffmpeg), or set -D" + PROPERTY + "=<folder> to a folder holding your own build and libfornax_av"));
    }

    /** The one file of library {@code name} in {@code dir}, by the platform's naming: libavcodec.so.63, libavcodec.63.dylib, avcodec-63.dll. */
    static Path library(Path dir, String name) {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        Pattern p = os.contains("mac") ? Pattern.compile("lib" + name + "\\.[0-9]+\\.dylib")
                : os.contains("win") ? Pattern.compile(name + "-[0-9]+\\.dll")
                : Pattern.compile("lib" + name + "\\.so\\.[0-9]+");
        List<Path> found;
        try (var s = Files.list(dir)) {
            found = s.filter(f -> p.matcher(f.getFileName().toString()).matches()).toList();
        } catch (java.io.IOException e) {
            throw new UnsatisfiedLinkError("could not list " + dir + ": " + e.getMessage());
        }
        if (found.size() != 1) throw new UnsatisfiedLinkError(found.size() + " files of lib" + name + " in " + dir + ", not one: " + found);
        return found.getFirst();
    }

    /** libfornax_av's file in {@code dir}. */
    static Path shim(Path dir) {
        Path f = dir.resolve(System.mapLibraryName(SHIM));
        if (!Files.isRegularFile(f)) throw new UnsatisfiedLinkError("no " + f.getFileName() + " in " + dir + " (fornax-av's shim: it comes in the fornax-ffmpeg jar, "
                + "and native/ffmpeg/build.sh builds it)");
        return f;
    }

    private static String platform() {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
        return (os.contains("mac") ? "macos" : os.contains("win") ? "windows" : "linux") + "-"
                + (arch.equals("amd64") || arch.equals("x86_64") ? "x86_64" : arch.equals("arm64") ? "aarch64" : arch);
    }
}
