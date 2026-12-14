package org.fornax4j.av;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;

/**
 * What the bundled ffmpeg build reads: its demuxers ({@link #containers}) and decoders ({@link #codecs}), by ffmpeg
 * configure's names. Read from the one list the build is made from, native/ffmpeg/allowlist.properties, which the
 * fornax-av jar carries as {@code org/fornax4j/av/formats.properties} (and each fornax-ffmpeg jar as
 * {@code META-INF/ffmpeg/formats.properties}): Opus, Vorbis, FLAC, MP3 and PCM WAV (μ-law and A-law too) in Ogg,
 * WebM/Matroska, MP3, FLAC and WAV. No AAC, H.264 or HEVC.
 *
 * @param containers the demuxers: {@code matroska} reads WebM too
 * @param codecs     the decoders: {@code mp3} and {@code mp3float} both decode MP3
 */
public record Formats(Set<String> containers, Set<String> codecs) {
    private static final Formats BUILD = load();

    public Formats {
        containers = java.util.Collections.unmodifiableSet(new LinkedHashSet<>(containers));   // in the list's order, for messages
        codecs = java.util.Collections.unmodifiableSet(new LinkedHashSet<>(codecs));
    }

    /** What this build reads. */
    public static Formats build() { return BUILD; }

    /** What the build reads, in words, for a message: its containers, then its codecs, in the list's order. */
    String describe() {
        return "this build reads the containers " + String.join(", ", ordered("demuxers")) + " (matroska is WebM too), with the codecs "
                + String.join(", ", ordered("decoders"));
    }

    private static Properties properties() {
        try (InputStream in = Formats.class.getResourceAsStream("formats.properties")) {
            if (in == null) throw new IllegalStateException("fornax-av's jar has no org/fornax4j/av/formats.properties");
            Properties p = new Properties();
            p.load(in);
            return p;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static java.util.List<String> ordered(String key) {
        String v = properties().getProperty(key, "");
        return Arrays.stream(v.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static Formats load() {
        return new Formats(new LinkedHashSet<>(ordered("demuxers")), new LinkedHashSet<>(ordered("decoders")));
    }

    /**
     * {@code wanted} narrowed to this build's {@code kind}: all of them when empty; else each must be one of them.
     *
     * @throws IllegalArgumentException naming one the build hasn't got, and what it has
     */
    static Set<String> narrow(Collection<String> wanted, Set<String> build, String kind) {
        if (wanted.isEmpty()) return build;
        for (String w : wanted)
            if (!build.contains(w)) throw new IllegalArgumentException("'" + w + "' isn't one of this build's " + kind + ": " + String.join(", ", build));
        return build.stream().filter(wanted::contains).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    }
}
