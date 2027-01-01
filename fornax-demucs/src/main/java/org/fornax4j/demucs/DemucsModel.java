package org.fornax4j.demucs;

import org.fornax4j.Audio;
import org.fornax4j.FailableModel;
import org.fornax4j.gpu.GpuGate;
import org.fornax4j.GpuWork;
import org.fornax4j.HfCache;
import org.fornax4j.Json;
import org.fornax4j.SingleModelEngine;
import org.fornax4j.hub.ModelReferences;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

/**
 * Splits music into stems (vocals, drums, bass, other, ...) in-process with Meta's HTDemucs, through stems.cpp (via
 * libfornax_demucs, a {@link SingleModelEngine}).
 *
 * <pre>{@code
 * try (var demucs = new DemucsModel(DemucsModel.Weights.HTDEMUCS)) {
 *     Stems s = demucs.separate(Audio.readWav(new File("song.wav")));
 *     s.vocals().writeWav(new File("song-vocals.wav"));
 *     s.backing().writeWav(new File("song-backing.wav"));
 *     Audio drums = s.get("drums");
 * }
 * }</pre>
 *
 * Audio at any sample rate goes in; the model runs at 44.1 kHz stereo, and the stems come back at the input's rate
 * and length. The mix is normalised by its mono mean and deviation first and the stems scaled back, as demucs does,
 * and split into overlapping 7.8 s segments that are cross-faded back together. Weights stay loaded until
 * {@link #close()}.
 *
 * <p>Threads: calls run one at a time, in arrival order, from any thread. {@link #separate} runs on the calling
 * thread, progress callback included; {@link #separateAsync} runs on this model's own platform thread and returns a
 * {@link CompletableFuture}, so a virtual thread awaiting it doesn't pin its carrier. {@link #cancel()} and
 * {@link #close()} are safe from any thread.
 */
public final class DemucsModel implements FailableModel, GpuWork {
    /**
     * Stem separation weights on Hugging Face that Fornax knows by name: stems.cpp's conversions of Meta's demucs
     * checkpoints (MIT, code and weights). Fetch one with the command that {@link #path()} prints when it's missing:
     * {@code fornax pull <name>} for a catalogue model, else {@code hf download}.
     */
    public enum Weights {
        /** HTDemucs v4 (42M parameters, 160 MB): drums, bass, other, vocals. demucs' default model. MIT. */
        HTDEMUCS("htdemucs-42M-v1.0-F32.gguf"),
        /** HTDemucs v4 with F16 weights (100 MB). MIT. */
        HTDEMUCS_F16("htdemucs-42M-v1.0-F16.gguf"),
        /** HTDemucs v4, six stems (27M, 104 MB): drums, bass, other, vocals, guitar, piano. MIT. */
        HTDEMUCS_6S("htdemucs_6s-27M-v1.0-F32.gguf"),
        /**
         * HTDemucs v4 fine-tuned (a bag of four 42M models, one per stem, 640 MB): the best of the four, at four times
         * the time. MIT.
         */
        HTDEMUCS_FT("htdemucs_ft-4x42M-v1.0-F32.gguf");

        public static final String REPO = "thepatch/htdemucs-GGUF";

        public final String repo = REPO, file;

        Weights(String file) { this.file = file; }

        public String path() { return HfCache.require(repo, file).toString(); }
        public boolean downloaded() { return HfCache.find(repo, file).isPresent(); }

        /**
         * The command that fetches this file: {@code fornax pull <name>} for a catalogue model's, else {@code hf download}.
         */
        public String downloadCommand() { return HfCache.fetchCommand(repo, file); }

        /** By name, ignoring case and '-' or '_': "htdemucs", "htdemucs-6s", "htdemucs_ft". */
        public static Weights named(String name) { return valueOf(name.toUpperCase().replace('-', '_')); }
    }

    /**
     * How to separate. {@code shifts} averages that many randomly time-shifted passes (demucs' {@code --shifts}; a
     * little cleaner, at {@code shifts} times the time), 0 for one deterministic pass. {@code overlap} between segments, in [0, 1);
     * negative is the model's own (0.25 for HTDemucs). {@code seed} picks the shifts.
     */
    public record Options(int shifts, float overlap, int seed) {
        public static final Options DEFAULT = new Options(0, -1, 0);

        public Options {
            if (shifts < 0 || shifts > 10) throw new IllegalArgumentException("shifts must be 0 to 10: " + shifts);
            if (!(overlap < 1)) throw new IllegalArgumentException("overlap must be below 1: " + overlap);
        }

        public Options withShifts(int n) { return new Options(n, overlap, seed); }
        public Options withOverlap(float o) { return new Options(shifts, o, seed); }
        public Options withSeed(int s) { return new Options(shifts, overlap, s); }
    }

    /** Hears how far a separation has got: {@code done} of {@code total} segment passes, on the separating thread. */
    @FunctionalInterface
    public interface Progress {
        void update(int done, int total);
    }

    private final SingleModelEngine engine;
    private final String name, backend;
    private final List<String> sources;
    private final int sampleRate, channels;
    private final boolean gpu;

    private static final ModelReferences.Engine ENGINE = new ModelReferences.Engine("DemucsModel", "stem-separation models",
            Set.of(), Set.of("gguf"), "a stems.cpp GGUF");

    /**
     * @param modelPath a stems.cpp GGUF, or a model reference to one, downloaded on first use:
     *                  {@code thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf}
     * @param gpu false runs on the CPU (on a machine with no GPU, also set {@code -Dfornax.allowCpu=true}: Fornax refuses
     *            to load its GPU build there otherwise)
     * @param cpuThreads threads for the CPU backend; 0 for one per physical core
     */
    public DemucsModel(String modelPath, boolean gpu, int cpuThreads) {
        modelPath = ModelReferences.path(modelPath, ENGINE);
        this.gpu = gpu;
        String config = "{\"model\": " + Json.quote(modelPath) + (gpu ? "" : ", \"device\": \"cpu\"") + ", \"cpu_threads\": "
                + cpuThreads + "}";
        engine = SingleModelEngine.open("fornax_demucs", "fornax_demucs", config, "demucs");
        Object info = Json.parse(engine.info());
        name = (String) Json.get(info, "name");
        backend = (String) Json.get(info, "backend");
        List<String> s = new ArrayList<>();
        if (Json.get(info, "sources") instanceof List<?> l) for (Object o : l) s.add((String) o);
        sources = List.copyOf(s);
        sampleRate = ((Number) Json.get(info, "sample_rate")).intValue();
        channels = ((Number) Json.get(info, "channels")).intValue();
    }

    /** A stems.cpp GGUF or a reference to one, on the GPU. */
    public DemucsModel(String modelPath) { this(modelPath, true, 0); }

    public DemucsModel(Weights w) { this(w.path(), true, 0); }

    /** The checkpoint: "htdemucs", "htdemucs_6s" or "htdemucs_ft". */
    public String name() { return name; }

    /** The ggml backend it runs on, e.g. "Vulkan0", or "CPU". */
    public String backend() { return backend; }

    /** The stems it makes, in order: "drums", "bass", "other", "vocals" (then "guitar", "piano" for htdemucs_6s). */
    public List<String> sources() { return sources; }

    /**
     * About what separating {@code audio} takes beside the model (#460): the input's stereo copy for the engine, and
     * each stem as the engine's output (its channels) and as the stereo arrays it is copied to (a mono model's channel
     * copied twice, as both sides). 15 minutes of a 44.1 kHz song into 4 stereo stems is about 2.7 GB.
     */
    public long workingBytes(Audio audio) { return workingBytes(audio.left().length, sources.size(), channels); }

    static long workingBytes(long frames, int sources, int channels) {
        return frames * Float.BYTES * (2L + (long) sources * (channels + 2));
    }

    /** The rate the model runs at (44100); input at another rate is resampled to it and the stems back. */
    public int sampleRate() { return sampleRate; }

    public Stems separate(Audio audio) { return separate(audio, Options.DEFAULT, null); }

    public Stems separate(Audio audio, Options options) { return separate(audio, options, null); }

    /**
     * Separates on the calling thread (pinning a virtual thread's carrier meanwhile: see {@link #separateAsync}).
     * progress may be null.
     *
     * @throws CancellationException if {@link #cancel()} stopped it
     */
    public Stems separate(Audio audio, Options options, Progress progress) {
        return stems(audio, engine.run(request(audio, options), audio, listener(progress)));
    }

    /** {@link #separate}, on this model's own platform thread. Cancelling the future stops the separation. */
    public CompletableFuture<Stems> separateAsync(Audio audio) { return separateAsync(audio, Options.DEFAULT, null); }

    /** {@link #separate}, on this model's own platform thread. Cancelling the future stops the separation. */
    public CompletableFuture<Stems> separateAsync(Audio audio, Options options, Progress progress) {
        String request;
        try { request = request(audio, options); }
        catch (IllegalArgumentException e) { return CompletableFuture.failedFuture(e); }   // as a run's failure would
        return engine.runAsync(request, audio, listener(progress), out -> stems(audio, out));
    }

    /**
     * Stops the separation in progress, from any thread: on the CPU and Metal within the segment being computed, on
     * Vulkan and HIP before the next segment (about 7.8 s of audio). That call throws a {@link CancellationException}.
     * A call that hasn't started isn't affected: cancel its future instead.
     */
    public void cancel() { engine.cancel(); }

    /** Whether a computation in this model failed part-way, so that every call throws ModelFailedException. */
    @Override public boolean failed() { return engine.failed(); }

    @Override public String failure() { return engine.failure(); }

    @Override public boolean keepsMemory() { return engine.keepsMemory(); }

    /**
     * False when it runs on the CPU ({@code gpu} false, or a CPU build: {@link SingleModelEngine#onGpu}): its runs then
     * take no turn of the GPU's gate.
     */
    @Override public boolean onGpu() { return gpu && engine.onGpu(); }

    /**
     * Its runs yield to more urgent GPU work after each pass: the provider binds its call's turn here, for the engine's
     * checkpoints ({@link SingleModelEngine#bindTurn}).
     */
    @Override public void bindTurn(GpuGate.Turn turn) { engine.bindTurn(turn); }

    /**
     * fornax_demucs_run's request, once the audio is known to have samples. Any negative overlap is the model's own, as
     * -1: -Infinity (which Options allows) isn't JSON.
     */
    static String request(Audio audio, Options o) {
        if (audio.left().length == 0) throw new IllegalArgumentException("no audio to separate");
        float overlap = o.overlap() < 0 ? -1 : o.overlap();
        return "{\"shifts\": " + o.shifts() + ", \"overlap\": " + overlap + ", \"seed\": " + Integer.toUnsignedString(o.seed()) + "}";
    }

    private static SingleModelEngine.Progress listener(Progress progress) { return progress == null ? null : progress::update; }

    /** The stems from the run's planes: each source's channels in turn, at the input's rate. */
    private Stems stems(Audio audio, SingleModelEngine.Output out) {
        List<Audio> stems = new ArrayList<>(sources.size());
        for (int s = 0; s < sources.size(); s++) {
            Audio a = out.audio(s * channels);
            stems.add(channels > 1 ? a : new Audio(a.left(), a.left().clone(), audio.sampleRate()));
        }
        return Stems.of(sources, stems);
    }

    /**
     * Frees the model. Idempotent, and safe while a call is in flight on another thread: it cancels that call, fails
     * queued async calls with a CancellationException, waits for the call to return, then frees.
     */
    @Override public void close() { engine.close(); }
}
