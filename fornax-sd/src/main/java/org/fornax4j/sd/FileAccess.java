package org.fornax4j.sd;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.fornax4j.Json;
import org.fornax4j.NativeLibrary;

import static java.lang.foreign.ValueLayout.*;

/**
 * Which files stable-diffusion.cpp may open for one model: the model files it was configured with, and those the
 * request in hand names (a LoRA, a latent upscaler), to read as models. Everything else is refused. sd.cpp opens files
 * named inside a prompt ({@code <image:photo.png>}), and a prompt may come from anywhere.
 */
final class FileAccess {
    /** sd_dgl_file_access_t's SD_DGL_FILE_READ_MODEL; the others read an image or a video, or write. */
    static final int READ_MODEL = 1;
    static final FunctionDescriptor DESCRIPTOR = FunctionDescriptor.of(JAVA_BOOLEAN, ADDRESS, JAVA_INT, ADDRESS);
    /** The text sd.cpp looks for, with the backslashes before it. */
    private static final Pattern MARKER = Pattern.compile("(\\\\*+)(<(?:image|embedding):)");
    private static final long MAX_INDEX = 64L << 20;

    private final Allowed configured;
    private volatile Allowed request = Allowed.NONE;
    /** For a test: refuse everything, the model's own files too, which shows the upcall is asked. */
    volatile boolean denyAll;

    FileAccess(Map<String, Object> options) { configured = Allowed.of(options, List.of()); }

    /** What the run in hand may read besides the model's own files. Nothing, until the next call, with no options. */
    void request(Map<String, Object> options, List<DiffusionModel.Lora> loras) { request = Allowed.of(options, loras); }

    void requestDone() { request = Allowed.NONE; }

    /** Looks at nothing on disk: the path may be a prompt's, and on Windows only asking about one can reach a network. */
    boolean allows(String path, int access) {
        if (denyAll || access != READ_MODEL) return false;
        try {
            Path p = Path.of(path).toAbsolutePath().normalize();
            return configured.has(p) || request.has(p);
        } catch (InvalidPathException e) {
            return false;
        }
    }

    /** Files by exact path, and the directories of diffusers models. */
    private record Allowed(Set<Path> files, Set<Path> dirs) {
        static final Allowed NONE = new Allowed(Set.of(), Set.of());

        static Allowed of(Map<String, Object> options, List<DiffusionModel.Lora> loras) {
            var out = new Allowed(new HashSet<>(), new HashSet<>());
            options.forEach((k, v) -> {
                if (!(v instanceof String s) || s.isBlank()) return;
                if (k.endsWith("_path")) out.add(Path.of(s));
                else if (k.equals("tokenizer")) tokenizers(s).forEach(out::add);
            });
            loras.forEach(l -> out.add(l.file()));
            return out;
        }

        /** sd.cpp's tokenizer option: one path, or main=, clip-l= and clip-g= paths between commas. */
        private static List<Path> tokenizers(String s) {
            if (s.indexOf('=') < 0) return List.of(Path.of(s));
            return Arrays.stream(s.split(",")).map(t -> Path.of(t.substring(t.indexOf('=') + 1))).toList();
        }

        private void add(Path given) {
            Path p = given.toAbsolutePath().normalize();
            put(p);
            if (p.toString().endsWith(".json")) shards(p);
        }

        private void put(Path p) {
            place(p);
            try { place(p.toRealPath()); } catch (IOException e) { /* not there: there is nothing to open */ }
        }

        private void place(Path p) {
            files.add(p);
            if (Files.isDirectory(p)) dirs.add(p);
        }

        /** The files an index of a split model names, which sd.cpp opens as the model: no others beside it. */
        private void shards(Path index) {
            try {
                if (Files.size(index) <= MAX_INDEX && Json.parse(Files.readString(index)) instanceof Map<?, ?> m
                        && m.get("weight_map") instanceof Map<?, ?> w)
                    for (Object f : Set.copyOf(w.values()))
                        if (f instanceof String name) put(index.resolveSibling(name).normalize());
            } catch (IOException | RuntimeException e) { /* not an index: it names nothing */ }
        }

        boolean has(Path p) { return files.contains(p) || dirs.stream().anyMatch(p::startsWith); }
    }

    /**
     * Refuses text in which sd.cpp would find a file to open: {@code <image:} or {@code <embedding:}, unless escaped as
     * it escapes them (an odd number of backslashes before). {@link #allows} is behind this, but can't tell an embedding
     * from the model's own file, and one read as the other aborts the process.
     */
    static void checkText(String key, Object value) {
        if (!(value instanceof String s)) return;
        Matcher m = MARKER.matcher(s);
        while (m.find())
            if (m.group(1).length() % 2 == 0)
                throw new IllegalArgumentException(key + " may not name a file (" + m.group(2) + "...>): give images as images, or escape it as \\" + m.group(2));
    }

    /** {@link #checkText} on every option that isn't itself a path. */
    static void checkTexts(Map<String, Object> options) {
        options.forEach((k, v) -> {
            if (!k.endsWith("_path") && !k.equals("tokenizer")) checkText(k, v);
        });
    }

    /** The upcall: never throws, as an exception thrown into sd.cpp's frames kills the JVM. */
    boolean onAccess(MemorySegment path, int access, MemorySegment data) {
        try { return allows(path.reinterpret(Long.MAX_VALUE).getString(0), access); } catch (Throwable t) { return false; }
    }

    MemorySegment stub(Arena arena) {
        try {
            MethodHandle h = MethodHandles.lookup().findVirtual(FileAccess.class, "onAccess",
                    MethodType.methodType(boolean.class, MemorySegment.class, int.class, MemorySegment.class)).bindTo(this);
            return NativeLibrary.linker().upcallStub(h, DESCRIPTOR, arena);
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
}
