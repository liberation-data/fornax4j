package org.fornax4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Asked before a model is loaded: whether it fits in memory. A model that can't fit is refused, one that may not is
 * loaded with a notice, and where that can't be told it is loaded.
 *
 * <p>A guess never refuses. What refuses is the part of a language model that must be in GPU memory when every layer goes
 * there. What other models and their working memory take is only a guess, so for those there is at most a notice. Nor is
 * a load that keeps layers on the CPU refused: those are mapped from the file, so needn't all be in memory at once.
 *
 * <p>A notice says how sure it is, in words and with what they rest on: "probably won't fit" when the layers a language
 * model must have on the GPU are over what is free once its KV cache is added, even a quarter smaller than its estimate,
 * and "may not fit" for anything closer or less well known. The KV cache counts only for
 * architectures known to have one in every layer: where layers are recurrent or share theirs, the estimate is far too much.
 * They aren't measured odds.
 *
 * <p>Where the reader says that what is free may read low ({@link Memory.Trust#MAY_READ_LOW}, a Mac's), more than is free
 * now has a notice, not a refusal: only more than the machine has refuses there.
 *
 * <p>A graphics card's memory and the system's are added up for a refusal, since what doesn't fit on the card may run
 * from the system's: a model over the card alone has a notice that says so.
 *
 * <p>It is an estimate and reserves nothing. {@code -Dfornax.memoryCheck=off} (or {@code FORNAX_MEMORY_CHECK=off})
 * turns it off.
 */
public final class MemoryCheck {
    private MemoryCheck() {}

    /** The property that turns the check off, with {@code off}. */
    public static final String PROPERTY = "fornax.memoryCheck";

    /**
     * A language model's load.
     * @param library the native library that loads it ({@code "fornax_llama"})
     * @param gguf the model, or the first file of a split one
     * @param others what is loaded with it (an mmproj)
     * @param gpuLayers as {@code LlamaModel}'s: negative for all
     * @param kvCache about what its context takes, in bytes
     * @param notice told, in a sentence, when it may not fit or that can't be told
     * @throws ModelTooLargeException if the machine can't hold it
     * @throws NotEnoughMemoryException if it doesn't fit in what is free, where that figure is firm (not on a Mac)
     */
    public static void languageModel(String library, Path gguf, Collection<Path> others, int gpuLayers, LongSupplier kvCache,
                                     Consumer<String> notice) {
        languageModel(library, gguf, others, gpuLayers, kvCache, () -> 0, notice);
    }

    /**
     * {@link #languageModel(String, Path, Collection, int, LongSupplier, Consumer)} for a sliding-window model whose
     * window cache is as large as its context, so that a chat keeps the start of its prompt: {@code windowCache} is
     * what that adds to the KV cache, over a cache of the window's size (0 for none), and is said in its words.
     */
    public static void languageModel(String library, Path gguf, Collection<Path> others, int gpuLayers, LongSupplier kvCache,
                                     LongSupplier windowCache, Consumer<String> notice) {
        languageModel(library, gguf, others, gpuLayers, kvCache, windowCache, notice, MemoryReader.thisMachine());
    }

    static void languageModel(String library, Path gguf, Collection<Path> others, int gpuLayers, LongSupplier kvCache,
                              Consumer<String> notice, MemoryReader reader) {
        languageModel(library, gguf, others, gpuLayers, kvCache, () -> 0, notice, reader);
    }

    static void languageModel(String library, Path gguf, Collection<Path> others, int gpuLayers, LongSupplier kvCache,
                              LongSupplier windowCache, Consumer<String> notice, MemoryReader reader) {
        if (off()) return;
        var gpu = gpu(library);
        long files = sizes(GgufWeights.files(gguf));
        long beside = sizes(others), kv = Math.clamp(kvCache.getAsLong(), 0, 1L << 60);
        var parts = parts(files, beside, kv, kv > 0 ? Math.clamp(windowCache.getAsLong(), 0, kv) : 0);
        if (!GgufWeights.kvOfEveryLayer(gguf)) parts = new Parts(parts.words(), 0);
        check(gguf.getFileName().toString(), need(gguf, gpuLayers, gpu, files, beside, kv), parts, gpu.flatMap(g -> reader.room(g && gpuLayers != 0)), notice);
    }

    /** What a language model takes. What is loaded with it is wanted on the GPU too, and so is its KV cache. */
    static Memory.Need need(Path gguf, int gpuLayers, Optional<Boolean> gpu, long files, long beside, long kv) {
        long wanted = atLeast(gpuLayers, gpu, GgufWeights.wanted(gguf), files);
        return new Memory.Need(atLeast(gpuLayers, gpu, GgufWeights.onGpu(gguf), files), files + beside + kv, wanted > 0 ? wanted + beside + kv : 0);
    }

    /** What another model takes, for all that is known: all of its files are wanted on the GPU. */
    static Memory.Need need(long files) { return new Memory.Need(0, files, files); }

    /** What refuses: nothing, unless every layer is known to go to the GPU. */
    static long atLeast(int gpuLayers, Optional<Boolean> gpu, long layers, long files) {
        return gpuLayers < 0 && gpu.orElse(false) ? Math.min(layers, files) : 0;
    }

    /** Another model's load, of these files, which is never refused: what is in memory at once is for its engine to say. */
    public static void files(String library, String name, Collection<Path> files, Consumer<String> notice) {
        files(library, name, files, notice, MemoryReader.thisMachine());
    }

    static void files(String library, String name, Collection<Path> files, Consumer<String> notice, MemoryReader reader) {
        if (off()) return;
        check(name, need(sizes(files)), new Parts("its files: some may be freed or kept off the GPU, and working memory isn't counted", 0),
                gpu(library).flatMap(reader::room), notice);
    }

    /**
     * {@link #files(String, String, Collection, Consumer)} with the working memory a run takes besides the files, as
     * measured for the engine and counted in the figure: a video clip's, which is several GB.
     *
     * @throws ModelTooLargeException   when the files and working memory are more than this machine has
     * @throws NotEnoughMemoryException when they are more than is free now
     */
    public static void files(String library, String name, Collection<Path> files, long working, Consumer<String> notice) {
        files(library, name, files, working, notice, MemoryReader.thisMachine());
    }

    static void files(String library, String name, Collection<Path> files, long working, Consumer<String> notice,
                      MemoryReader reader) {
        if (off()) return;
        long weights = sizes(files);
        check(name, need(weights + working), new Parts("its files " + gb(weights) + ", working memory " + gb(working)
                + ", measured", 0), gpu(library).flatMap(reader::room), notice);
    }

    /** Whether a model of a given size fits this machine's memory, as {@link #fit} answers it. */
    public enum Fit {
        /** It fits, leaving the room the rest of the machine wants. */
        FITS,
        /** It fits, but leaves little room for anything else. */
        LITTLE_ROOM,
        /** More than is free now. */
        NOT_NOW,
        /** More than this machine has for it. */
        TOO_LARGE,
        /** What is free can't be read here, or the check is off. */
        UNKNOWN
    }

    /**
     * Whether a model of {@code bytes}, its files and its working memory together, would fit this machine's memory now,
     * loaded by {@code library}: on its GPU where the library uses one. For choosing among a model's variants before
     * one is downloaded, as {@link #files} would warn or refuse once it is.
     */
    public static Fit fit(String library, long bytes) { return fit(library, bytes, MemoryReader.thisMachine()); }

    static Fit fit(String library, long bytes, MemoryReader reader) {
        if (off()) return Fit.UNKNOWN;
        return fit(new Memory.Need(bytes, bytes, bytes), gpu(library).flatMap(reader::room));
    }

    static Fit fit(Memory.Need need, Optional<Memory.Room> room) {
        return switch (Memory.answer(need, room)) {
            case FITS -> Fit.FITS;
            case JUST -> Fit.LITTLE_ROOM;
            case NOT_NOW -> Fit.NOT_NOW;
            case NEVER -> Fit.TOO_LARGE;
            case UNKNOWN -> Fit.UNKNOWN;
        };
    }

    /** What a language model's figure is made of. */
    static Parts parts(long files, long others, long kv) { return parts(files, others, kv, 0); }

    /**
     * What a language model's figure is made of, {@code window} of its KV cache what a sliding-window model's window cache
     * at the context's size adds for reusing a prompt's start (0 for none).
     */
    static Parts parts(long files, long others, long kv, long window) {
        return new Parts("weights " + gb(files) + (others > 0 ? ", with it " + gb(others) : "") + (kv > 0 ? ", KV cache " + gb(kv) + ", estimated" : "")
                + (kv > 0 && window > 0 ? " (window cache at full context, +" + gb(window) + ", for prompt reuse)" : "")
                + "; working memory isn't counted", kv);
    }

    /** What a need is made of, in words, and how much of it is the KV cache's estimate: 0 where that may be far too much. */
    record Parts(String words, long kv) {}

    /**
     * Whether what must be on the GPU, with the KV cache, is over the most that could be free, and would be were the KV
     * cache a quarter smaller. The rest of the weights doesn't count: it is mapped from the file.
     */
    static boolean probable(Memory.Need need, long kv, Memory.Room room) {
        return need.atLeast() > 0 && need.atLeast() + kv - kv / 4 > room.free();
    }

    private static String notice(String name, Memory.Need need, Parts parts, Memory.Room room) {
        return about(name, need, parts, room) + (room.vram() == null || room.vram().kindRead() ? ""
                : ". Whether the GPU has memory of its own couldn't be read: it is taken to");
    }

    private static String about(String name, Memory.Need need, Parts parts, Memory.Room room) {
        boolean probable = probable(need, parts.kv(), room);
        String it = name + (probable ? " probably won't fit: it needs about " : " may not fit: it needs about ") + gb(need.likely()) + " of memory (" + parts.words() + "), and ";
        if (probable) return it + gb(room.free()) + " is free. A smaller model, quant or context needs less";
        if (need.likely() <= room.easily() - room.kept() && room.overCards(need))   // in all there is room: not on the card
            return name + " may not fit on the graphics card: it wants about " + gb(need.onGpu()) + " there, of " + gb(need.likely()) + " in all (" + parts.words() + "), and "
                    + gb(room.vram().cardsFree()) + " is free. What doesn't fit may run from the system's memory, and slower, or not load";
        boolean limit = room.limited() && need.likely() <= room.free();   // over what is free anyway, it isn't why
        long has = room.limited() && !limit ? room.free() : room.easily();
        return it + gb(has) + " is free"
                + (need.likely() > has ? "" : ", of which " + gb(Math.min(room.vram() == null ? room.reserve() : room.kept(), has)) + " is best left for the rest of the machine")
                + (limit ? ", going by this process's memory limit, which may not count what a GPU uses" : "");
    }

    static void check(String name, Memory.Need need, Parts parts, Optional<Memory.Room> room, Consumer<String> notice) {
        switch (Memory.answer(need, room)) {
            case NEVER -> throw new ModelTooLargeException(name + " needs at least " + gb(need.atLeast()) + " of memory, and this machine has "
                    + gb(room.orElseThrow().total()) + " for it. Try a smaller model or quant");
            case NOT_NOW -> {
                var r = room.orElseThrow();
                String it = name + " needs at least " + gb(need.atLeast()) + " of memory, and " + gb(r.free());
                if (r.trust() == Memory.Trust.FIRM)
                    throw new NotEnoughMemoryException(it + " is free now. Close something that uses a lot, or try a smaller model or quant");
                notice.accept(it + " reads as free now, but that may read low while a model's file is mapped, so it is loaded anyway."
                        + " If it fails, close something that uses a lot, or try a smaller model or quant");
            }
            case JUST -> notice.accept(notice(name, need, parts, room.orElseThrow()));
            case UNKNOWN -> notice.accept("couldn't check whether " + name + " fits in memory: what is free, or what it will run on, isn't known here");
            case FITS -> {}
        }
    }

    /** The most memory a model could have on this machine, on its GPU or not; empty when that can't be read, or the check is off. */
    public static OptionalLong most() { return most(MemoryReader.thisMachine()); }

    static OptionalLong most(MemoryReader reader) {
        if (off()) return OptionalLong.empty();
        var gpu = reader.room(true);
        var cpu = reader.room(false);
        if (gpu.isEmpty() || cpu.isEmpty()) return OptionalLong.empty();   // beside a GPU whose memory isn't known
        return OptionalLong.of(Math.max(gpu.get().total(), cpu.get().total()));
    }

    static boolean off() { return off(System.getProperty(PROPERTY, System.getenv("FORNAX_MEMORY_CHECK"))); }

    static boolean off(String setting) { return setting != null && setting.trim().toLowerCase(Locale.ROOT).equals("off"); }

    /** Whether the library runs on the GPU; empty when that isn't known (no library, or one that may run on the CPU). */
    private static Optional<Boolean> gpu(String library) {
        Optional<Path> file = NativeLibrary.locate(library).or(() -> NativeLibrary.bundled(library));
        if (file.isEmpty()) return Optional.empty();
        boolean gpu = GpuCheck.linksTo(file.get()) != GpuCheck.Gpu.NONE;
        return gpu && (GpuCheck.allowCpu() || mayHideGpu(System.getenv())) ? Optional.empty() : Optional.of(gpu);
    }

    /** ggml's own settings that may leave a build without its GPU, which GpuCheck lets load, or keep large tensors off it. */
    private static final List<String> MAY_HIDE_GPU = List.of("GGML_VK_VISIBLE_DEVICES", "GGML_DISABLE_VULKAN", "GGML_METAL_DEVICES", "GGML_METAL_BF16_DISABLE",
            "GGML_VK_FORCE_MAX_BUFFER_SIZE", "GGML_VK_FORCE_MAX_ALLOCATION_SIZE");

    /** Whether one of those is set. */
    static boolean mayHideGpu(Map<String, String> env) {
        return MAY_HIDE_GPU.stream().anyMatch(env::containsKey);
    }

    /** A file that isn't there counts for nothing: its load says so. */
    private static long sizes(Collection<Path> files) {
        long n = 0;
        for (Path f : files) {
            try { n += Files.size(f); } catch (IOException e) { /* the load's to report */ }
        }
        return n;
    }

    private static String gb(long bytes) { return String.format(Locale.ROOT, "%.1f GB", bytes / 1e9); }
}
