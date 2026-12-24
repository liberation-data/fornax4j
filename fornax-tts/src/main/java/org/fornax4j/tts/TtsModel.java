package org.fornax4j.tts;

import org.fornax4j.Audio;
import org.fornax4j.Call;
import org.fornax4j.FailableModel;
import org.fornax4j.GpuWork;
import org.fornax4j.HfCache;
import org.fornax4j.ModelFailedException;
import org.fornax4j.ModelThread;
import org.fornax4j.NativeLibrary;
import org.fornax4j.Once;
import org.fornax4j.api.Voice;
import org.fornax4j.hub.GgufHeader;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelReferences;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.StreamOverflowException;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * A text-to-speech model running in-process through llama.cpp's audio generation (via libfornax_tts). One engine runs
 * every TTS model llama.cpp supports: a backbone GGUF plus its mmproj GGUF (the audio decoder and the model's
 * predefined voices). See {@link Weights} for the ones Fornax knows by name.
 * Weights stay loaded until {@link #close()}.
 *
 * <p>Threads: calls run one at a time, in arrival order, from any thread. {@link #speak} runs on the calling thread,
 * callback included; {@link #speakAsync} runs on this model's own platform thread and returns a
 * {@link CompletableFuture}, so a virtual thread awaiting it doesn't pin its carrier. {@link #cancel()} and
 * {@link #close()} are safe from any thread.
 */
public final class TtsModel implements FailableModel, GpuWork {
    /**
     * The engine's functions, bound on first use rather than as this class initialises: a library that can't be found
     * or loaded then fails that use, not the class, and the next use tries again ({@link Once}).
     */
    private static final class N {
        final NativeLibrary lib = NativeLibrary.load("fornax_tts");
        final MethodHandle lastError = lib.function("fornax_tts_last_error", FunctionDescriptor.of(ADDRESS));
        final MethodHandle create = lib.function("fornax_tts_create",
                FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT));
        final MethodHandle info = lib.function("fornax_tts_info",
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle voiceName = lib.function("fornax_tts_voice_name",
                FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT));
        final MethodHandle speak = lib.function("fornax_tts_speak", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_FLOAT, JAVA_INT, JAVA_FLOAT, JAVA_INT,
                ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        final MethodHandle free = lib.function("fornax_tts_free", FunctionDescriptor.ofVoid(ADDRESS));
        final MethodHandle failed = lib.function("fornax_tts_failed", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final MethodHandle destroy = lib.function("fornax_tts_destroy", FunctionDescriptor.of(JAVA_INT, ADDRESS));
    }
    private static final Once<N> NATIVE = new Once<>(N::new);

    /** The engine's functions, bound now if they weren't yet: a library that can't be loaded throws its error again each time. */
    private static N n() { return NATIVE.get(); }

    /**
     * The shim's return code for speech whose computation failed part-way, and for every later call of that model: its
     * audio is dropped, and the model must be closed, which frees it, and loaded again (native/fornax_failed.h). Its close
     * returns it too when the free itself failed part-way (a lost device): what it holds is kept then.
     */
    static final int DEAD = 17;

    private static final FunctionDescriptor AUDIO_CB = FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT, ADDRESS);
    private static final MethodHandle ON_AUDIO;
    static {
        try {
            ON_AUDIO = MethodHandles.lookup().findStatic(TtsModel.class, "onAudio",
                    MethodType.methodType(int.class, Sink.class, MemorySegment.class, long.class, int.class, MemorySegment.class));
        } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }
    private record Sink(Call call, int sampleRate, Consumer<Audio> consumer) {}

    /**
     * The audio upcall, bound to its call's sink in that call's own stub (not a thread-local, which a call to another
     * model from inside a consumer would replace and then clear). Nothing may escape it: an exception thrown into the engine's frames kills the JVM. So a
     * consumer's exception is recorded in the call, speech stops, and {@link #speak} rethrows it on return.
     */
    private static int onAudio(Sink sink, MemorySegment pcm, long frames, int channels, MemorySegment user) {
        try {
            float[] f = pcm.reinterpret(frames * channels * Float.BYTES).toArray(JAVA_FLOAT);
            sink.consumer().accept(Pcm.toAudio(f, channels, sink.sampleRate()));
        } catch (Throwable t) {
            sink.call().fail(t);
        }
        return sink.call().stopRequested() ? 1 : 0;
    }

    /**
     * TTS weights on Hugging Face that Fornax knows by name (all run through this one engine). Fetch one with the
     * command that {@link #model()} prints when it's missing: {@code fornax pull <name>} for a catalogue model, else
     * {@code hf download}.
     */
    public enum Weights {
        /** Kokoro-82M: 54 voices (American and British English, plus 7 other languages). Apache-2.0. */
        KOKORO("ggml-org/Kokoro-82M-GGUF", "Kokoro-82M-F32.gguf", "mmproj-Kokoro-82M-F16.gguf"),
        /** Zyphra ZONOS3-Mini: 27 voices (American, British and Irish English, plus 9 other languages). Apache-2.0. */
        ZONOS3("ggml-org/ZONOS3-Mini-GGUF", "ZONOS3-Mini-Q8_0.gguf", "mmproj-ZONOS3-Mini-F32.gguf"),
        /**
         * LiquidAI LFM3-Audio-2B: voices "female" (default) and "male". The LFM Open License v1.0, not open source: no
         * commercial use by an organisation with US$10M or more in annual revenue.
         */
        LFM3_AUDIO("LiquidAI/LFM3-Audio-2B-GGUF", "LFM3-Audio-2B-Q8_0.gguf", "mmproj-LFM3-Audio-2B-F16.gguf"),
        /** tiny-voca (4.5M parameters): voices M2 (default) and F2. Apache-2.0. */
        TINY_VOCA("ggml-org/tiny-voca-GGUF", "tiny-voca-F32.gguf", "mmproj-tiny-voca-F32.gguf"),
        /** Chatterbox Turbo: one voice, "default". MIT. */
        CHATTERBOX_TURBO("ggml-org/chatterbox-turbo-GGUF", "chatterbox-turbo-Q8_0.gguf", "mmproj-chatterbox-turbo-F16.gguf"),
        /** Soprano-1.1-80M: one fixed voice (American English, female). Apache-2.0. */
        SOPRANO("ggml-org/Soprano-1.1-80M-GGUF", "Soprano-1.1-80M-F32.gguf", "mmproj-Soprano-1.1-80M-F16.gguf"),
        /**
         * OpenBMB VoxCPM2 (2B): no predefined voices; a description in parentheses at the start of the text designs
         * one, e.g. "(A calm male narrator)Hello". Apache-2.0.
         */
        VOXCPM2("ggml-org/VoxCPM2-GGUF", "VoxCPM2-Q8_0.gguf", "mmproj-VoxCPM2-BF16.gguf"),
        /**
         * Qwen3-TTS-12Hz-1.7B-Base: clones a reference clip ("@clip.wav"), and with its transcript beside it
         * ("clip.wav.txt") continues that speaker, which holds an accent far better than the sound alone. Apache-2.0.
         * This mmproj (ggml-org's) has no reference encoder, so it ignores the transcript and clones from the sound
         * only; scripts/convert-qwen3-tts.sh converts one that has it, to load by path.
         */
        QWEN3_TTS("ggml-org/Qwen3-TTS-12Hz-1.7B-Base-GGUF", "Qwen3-TTS-12Hz-1.7B-Base-Q8_0.gguf", "mmproj-Qwen3-TTS-12Hz-1.7B-Base-Q8_0.gguf");

        public final String repo, modelFile, mmprojFile;

        Weights(String repo, String modelFile, String mmprojFile) {
            this.repo = repo; this.modelFile = modelFile; this.mmprojFile = mmprojFile;
        }

        public String model() { return HfCache.require(repo, modelFile).toString(); }
        public String mmproj() { return HfCache.require(repo, mmprojFile).toString(); }
        public boolean downloaded() { return HfCache.find(repo, modelFile).isPresent() && HfCache.find(repo, mmprojFile).isPresent(); }

        /**
         * The command that fetches these weights: {@code fornax pull <name>} for a catalogue model's, else
         * {@code hf download}.
         */
        public String downloadCommand() { return HfCache.fetchCommand(repo, modelFile, mmprojFile); }

        /**
         * By name, ignoring case and '-' vs '_': "kokoro", "zonos3", "lfm3-audio", "tiny-voca", "chatterbox-turbo", ...
         * Upper-cased in {@link Locale#ROOT}, so a Turkish default locale doesn't turn "lfm3-audio" into "LFM3_AUDİO".
         */
        public static Weights named(String name) {
            return valueOf(name.toUpperCase(Locale.ROOT).replace('-', '_'));
        }
    }

    /**
     * lang null = the model's default. temperature &lt; 0 = the model's default. seed -1 = random.
     * speed &lt;= 0 = the model's own pace; another is the engine's own pacing, which only some models have (Kokoro,
     * ZONOS3, Tiny Voca), and which a model without it refuses. {@link SpeechGeneration#speak} gives every model a speed:
     * the engine's pacing where it is the rate asked for ({@link #pacesNatively}, Kokoro's), else a stretch.
     * maxFrames &lt;= 0 = the model's limit.
     */
    public record Options(String lang, float temperature, int seed, float speed, int maxFrames) {
        public static final Options DEFAULT = new Options(null, -1, -1, 0, 0);
        public Options withSeed(int s) { return new Options(lang, temperature, s, speed, maxFrames); }
        public Options withLang(String l) { return new Options(l, temperature, seed, speed, maxFrames); }
        public Options withTemperature(float t) { return new Options(lang, t, seed, speed, maxFrames); }
        public Options withSpeed(float s) { return new Options(lang, temperature, seed, s, maxFrames); }
        public Options withMaxFrames(int n) { return new Options(lang, temperature, seed, speed, n); }
    }

    private final MemorySegment handle;
    private final int sampleRate, channels;
    private final List<String> voices;
    /** {@link #voices}, each with what the model says of it ({@link Voices#described}). */
    private final List<Voice> voiceDetails;
    /** Whether a speed goes to the model itself ({@link #pacesNatively}). */
    private final boolean pacesNatively;
    private final ModelThread thread;
    /** What the shim said when a computation in this model failed part-way; null while none has. Set on the model's thread. */
    private volatile String failure;
    /** Whether its close kept what it holds. */
    private volatile boolean kept;

    private static final ModelReferences.Engine ENGINE = new ModelReferences.Engine("TtsModel", "text-to-speech models",
            Set.of(ModelSet.Kind.SPEECH), Set.of("gguf"), "a GGUF speech model");

    /**
     * @param modelPath  the model's GGUF, or a model reference or catalogue alias, downloaded on first use: an alias
     *                   ({@code kokoro}) brings its mmproj; a reference ({@code ggml-org/Kokoro-82M-GGUF:F32}) needs it
     *                   given too
     * @param mmprojPath the model's mmproj, or a reference to it
     *                   ({@code ggml-org/Kokoro-82M-GGUF:mmproj-Kokoro-82M-F16.gguf}); null with an alias
     * @param gpuLayers  -1 offloads every layer
     * @param contextSize 0 uses llama.cpp's default for the model
     */
    public TtsModel(String modelPath, String mmprojPath, int gpuLayers, int contextSize) {
        String given = modelPath;
        if (mmprojPath == null && given != null && (ModelReferences.isPath(given) || ModelCatalog.byName(given.strip()).isEmpty()))
            throw new NullPointerException("mmprojPath: " + given + " needs its mmproj (its voices and audio decoder)");   // before fetching the model
        if (mmprojPath != null) ModelReferences.check(mmprojPath, ENGINE);   // a wrong one refused before fetching the model
        Optional<Map<String, Path>> model = ModelReferences.locate(given, ENGINE);
        if (mmprojPath == null && model.isPresent() && model.get().containsKey("mmproj")) mmprojPath = model.get().get("mmproj").toString();
        if (mmprojPath == null) throw new NullPointerException("mmprojPath: " + given + " needs its mmproj (its voices and audio decoder)");
        String mm = mmprojPath;
        mmprojPath = ModelReferences.locate(mm, ENGINE).map(f -> f.getOrDefault("mmproj", f.get("gguf")).toString()).orElse(mm);   // an alias: its mmproj
        modelPath = model.map(f -> f.get("gguf").toString()).orElse(given);
        try (Arena a = Arena.ofConfined()) {
            handle = (MemorySegment) n().create.invokeExact(NativeLibrary.cString(a, modelPath), NativeLibrary.cString(a, mmprojPath), gpuLayers, contextSize);
            if (handle.equals(MemorySegment.NULL)) throw new IllegalStateException("fornax_tts_create: " + error());
            MemorySegment rate = a.allocate(JAVA_INT), ch = a.allocate(JAVA_INT), nv = a.allocate(JAVA_INT);
            n().info.invokeExact(handle, rate, ch, nv);
            sampleRate = rate.get(JAVA_INT, 0);
            channels = Math.max(1, ch.get(JAVA_INT, 0));
            List<String> v = new ArrayList<>();
            for (int i = 0; i < nv.get(JAVA_INT, 0); i++) v.add(NativeLibrary.string((MemorySegment) n().voiceName.invokeExact(handle, i)));
            voices = List.copyOf(v);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        voiceDetails = Voices.described(GgufHeader.read(Path.of(mmprojPath)).get(Voices.PROJECTOR) instanceof String p
                ? p : null, voices);
        pacesNatively = SpeechGeneration.paces(GgufHeader.read(Path.of(modelPath)));
        MemorySegment h = handle;
        thread = new ModelThread(java.nio.file.Path.of(modelPath).getFileName().toString(), () -> {
            try {
                if ((int) n().destroy.invokeExact(h) != DEAD) return;
                // its free failed part-way (a lost device): what is left is kept until the process ends, and it has failed
                if (failure == null) failure = error();
                kept = true;
            } catch (Throwable t) { throw new RuntimeException(t); }
        });
    }

    public TtsModel(String modelPath, String mmprojPath) { this(modelPath, mmprojPath, -1, 0); }

    /** A catalogue alias ({@code kokoro}), with its mmproj, downloaded on first use. */
    public TtsModel(String alias) { this(alias, null, -1, 0); }

    public TtsModel(Weights w) { this(w.model(), w.mmproj()); }

    /**
     * Whether a speed is the model's own pacing ({@link Options#speed} goes to the engine): only for a model whose pace
     * comes out as the rate asked for. Otherwise {@link SpeechGeneration#speak} stretches its speech.
     */
    public boolean pacesNatively() { return pacesNatively; }

    public int sampleRate() { return sampleRate; }

    /** The model's predefined voices, the default first. Empty for a model without any (Soprano, VoxCPM2). */
    public List<String> voices() { return voices; }

    /**
     * {@link #voices()}, in the same order, each with its language and gender where the model's voices' names say them
     * (Kokoro's: {@code af_heart} is American English, female), else null: as fornax-api's
     * {@link org.fornax4j.api.ModelInfo#voices()} lists them without loading the model.
     */
    public List<Voice> voiceDetails() { return voiceDetails; }

    /**
     * Stops the speech in progress (from any thread); the call returns the audio so far. Only a streaming call (one
     * with a chunk callback or subscriber) can stop early: without one, the engine decodes in one go and doesn't check.
     */
    public void cancel() { thread.cancel(); }

    /**
     * Where streamed chunks are delivered ({@link #speakAsync(String, String, Options, Flow.Subscriber)}), and how
     * many a subscriber may fall behind before speech stops with a {@link StreamOverflowException}.
     * By default: a virtual thread, and {@value ModelThread#DEFAULT_BUFFER} chunks.
     */
    public TtsModel streamOn(Executor executor, int bufferSize) {
        thread.streamOn(executor, bufferSize);
        return this;
    }

    /** {@link #speak(String, String, Options, Consumer)} without streaming, on this model's thread. */
    public CompletableFuture<Audio> speakAsync(String text, String voice, Options o) {
        return thread.submit(c -> speakOn(c, text, voice, o, null));
    }

    /**
     * Speech on this model's thread, each chunk going to chunks through a bounded buffer on the stream executor
     * ({@link #streamOn}); the future holds all of it. A subscriber that falls a whole buffer behind stops the speech
     * and gets a {@link StreamOverflowException}; cancelling the subscription (or the future) stops it too.
     */
    public CompletableFuture<Audio> speakAsync(String text, String voice, Options o, Flow.Subscriber<? super Audio> chunks) {
        return thread.<Audio, Audio>submit((c, sink) -> speakOn(c, text, voice, o, sink), chunks);
    }

    /** A cold publisher of speech chunks: each subscription speaks the text once. */
    public Flow.Publisher<Audio> speakStream(String text, String voice, Options o) {
        return thread.<Audio>publisher((c, sink) -> speakOn(c, text, voice, o, sink));
    }

    /** Speaks text with a voice (null for the model's default). */
    public Audio speak(String text, String voice) { return speak(text, voice, Options.DEFAULT, null); }

    /** Speaks text, streaming the audio to onChunk as it's decoded; returns all of it. */
    public Audio speak(String text, String voice, Consumer<Audio> onChunk) { return speak(text, voice, Options.DEFAULT, onChunk); }

    /**
     * Speaks text with a voice (null for the model's default). onChunk (optional) streams the audio as it's decoded;
     * the returned Audio holds all of it either way.
     *
     * <p>A voice is one of {@link #voices()}, a word the model takes in its prompt (LFM3-Audio's "male"), or
     * {@code "@<path>"}: a WAV or MP3 clip to speak like, for the models that clone (VoxCPM2, Qwen3-TTS). A
     * {@code <path>.txt} beside the clip, holding what it says, lets the model continue that speaker rather than only
     * imitate the sound, which holds an accent much steadier.
     */
    public Audio speak(String text, String voice, Options o, Consumer<Audio> onChunk) {
        return thread.run(c -> speakOn(c, text, voice, o, onChunk));
    }

    /**
     * Whether a computation in this model failed part-way, so that every call throws {@link ModelFailedException}. The
     * native breaker's state, as the model's thread last saw it: another thread can't read the handle, which close may be
     * freeing.
     */
    @Override public boolean failed() { return failure != null; }

    @Override public String failure() { return failure; }

    /** Whether its close kept its memory (17 from fornax_tts_destroy). */
    @Override public boolean keepsMemory() { return kept; }

    /**
     * False for a CPU build ({@link NativeLibrary#gpuBuild}): its speech then takes no turn of the GPU's gate. A GPU
     * build's model takes one even with no layer offloaded, as llama.cpp still runs a prompt's batches on the GPU (its op
     * offload).
     */
    @Override public boolean onGpu() { return n().lib.gpuBuild(); }

    private Audio speakOn(Call call, String text, String voice, Options o, Consumer<Audio> onChunk) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment cb = MemorySegment.NULL;
            if (onChunk != null) {  // with a callback the engine streams (decodes chunk by chunk); without, it doesn't
                cb = NativeLibrary.linker().upcallStub(
                        MethodHandles.insertArguments(ON_AUDIO, 0, new Sink(call, sampleRate, onChunk)), AUDIO_CB, a);
            }
            MemorySegment pcm = a.allocate(ADDRESS), nFrames = a.allocate(JAVA_LONG), nGen = a.allocate(JAVA_INT);
            int rc = (int) n().speak.invokeExact(handle, NativeLibrary.cString(a, text), cstr(a, voice), cstr(a, o.lang()), o.temperature(),
                    o.seed(), o.speed(), o.maxFrames(), cb, MemorySegment.NULL, pcm, nFrames, nGen);
            MemorySegment p = pcm.get(ADDRESS, 0);
            float[] f = new float[0];
            if (!p.equals(MemorySegment.NULL)) {
                f = p.reinterpret(nFrames.get(JAVA_LONG, 0) * channels * Float.BYTES).toArray(JAVA_FLOAT);
                n().free.invokeExact(p);
            }
            // a failed computation first: a consumer's exception mustn't hide that the model can't be used any more. The
            // handle is open (this is the model's thread), so the breaker itself can be asked.
            if (rc == DEAD || rc != 0 && (int) n().failed.invokeExact(handle) != 0) {
                String message = error();
                if (failure == null) failure = message;
                throw new ModelFailedException("the model failed (rc=" + rc + "): " + message);
            }
            call.rethrow();
            if (rc != 0) throw new IllegalStateException("tts failed (rc=" + rc + "): " + error());
            return Pcm.toAudio(f, channels, sampleRate);
        } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
    }

    private static MemorySegment cstr(Arena a, String s) { return s == null ? MemorySegment.NULL : NativeLibrary.cString(a, s); }

    private static String error() {
        try { return NativeLibrary.string((MemorySegment) n().lastError.invokeExact()); }
        catch (Throwable t) { return t.toString(); }
    }

    /**
     * Frees the weights. Idempotent, and safe while a call is in flight on another thread: it cancels that call (or,
     * for a call that can't stop early, waits for it), fails queued async calls with a CancellationException, then frees.
     * @throws IllegalStateException if called from inside this model's own callback
     */
    @Override public void close() { thread.close(); }
}
