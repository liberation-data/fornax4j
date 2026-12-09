package org.liberationdata.fornax.cli;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.cli.Args.UsageException;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.llama.SpeechRecognition;
import org.liberationdata.fornax.whisper.WhisperModel;
import org.liberationdata.fornax.whisper.WhisperModel.Alignment;
import org.liberationdata.fornax.whisper.WhisperModel.Options;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * {@code fornax transcribe}: a WAV file to text, or to words with their times, with a whisper.cpp model; or to text
 * alone with Qwen3-ASR or LFM3-Audio through llama.cpp, which are faster but time no words.
 */
final class Transcribe {
    static final Set<String> OPTIONS = Set.of("model", "language");
    static final Set<String> FLAGS = Set.of("words", "vad", Fit.FLAG);
    static final String MODEL = "whisper-base.en";
    /** The voice activity detector --vad uses: the catalogue's. */
    static final String VAD = "silero-vad";

    static final String USAGE = """
            usage: fornax transcribe <audio.wav> [options]

            Prints what is said in a WAV file (any rate, mono or stereo; convert other formats first, e.g.
            ffmpeg -i in.mp3 in.wav). The model is pulled first if it isn't downloaded yet.

              --model M            whisper-base.en (default: English, small and fast), whisper-large-v3-turbo (99
                                   languages), org/name:file.bin or a path to a whisper.cpp model; or, for text only,
                                   qwen3-asr-0.6b (30 languages, about twice large-v3-turbo's speed), qwen3-asr-1.7b
                                   or lfm3-audio-asr (LFM3-Audio 2B; LFM Open License, not open source)
              --language xx        the language spoken (default: detected; an .en model hears English only). Whisper
                                   and lfm3-audio-asr only
              --words              a line per word instead: start and end in seconds, then the word. Whisper only
              --vad                transcribe only the speech that voice activity detection (silero-vad, pulled
                                   first if it isn't downloaded) finds, so silence isn't heard as words and long
                                   gaps are skipped. Whisper only
              --force              load it even if it looks too big for the memory there is""";

    static int run(Args a, FornaxHub hub, PrintStream out, PrintStream err) throws IOException {
        String wav = a.positional(0);
        if (wav == null) throw new UsageException("which audio file?");
        if (a.positional().size() > 1) throw new UsageException("one audio file at a time, not " + a.positional());
        String spec = a.option("model", MODEL);
        boolean textOnly = textOnly(spec);
        if (textOnly && a.has("words"))
            throw new UsageException(spec + " gives text only, with no word times: --words needs a Whisper model (" + whisperIds() + ")");
        if (textOnly && a.has("vad"))
            throw new UsageException(spec + " hears each piece of the audio whole: --vad is for a Whisper model (" + whisperIds() + ")");
        if (textOnly && a.option("language", null) != null && !takesLanguage(spec))
            throw new UsageException(spec + " detects the language itself: --language is for " + SpeechRecognition.languageIds());
        if (textOnly && a.option("language", null) != null) {   // an unknown one, before the model is fetched or loaded
            try { recogniser(spec).spoken(a.option("language", null)); }
            catch (IllegalArgumentException e) { throw new UsageException(spec + ": " + e.getMessage()); }
        }
        if (!textOnly && ModelCatalog.byName(spec).isEmpty() && spec.toLowerCase(Locale.ROOT).endsWith(".gguf"))
            throw new UsageException(spec + " isn't a whisper.cpp model; Qwen3-ASR and LFM3-Audio load by their aliases (" + asrIds()
                    + "), which brings its mmproj");
        Path in = Path.of(wav);
        if (!Files.isRegularFile(in)) throw new Main.Failure("no such file: " + wav);
        Audio audio;
        try { audio = Audio.readWav(in.toFile()); }
        catch (IOException e) {
            throw new Main.Failure(wav + ": " + e.getMessage() + " (convert other formats first, e.g. ffmpeg -i in.mp3 in.wav)");
        }
        if (textOnly && SpeechRecognition.tooShort(audio)) {
            out.print("\n");
            out.flush();
            err.printf(Locale.ROOT, "[fornax] %.0f ms of audio: too short to hear anything in%n", audio.seconds() * 1000);
            return 0;
        }
        var m = Models.fetch(spec, Kind.TRANSCRIPTION, "transcribe", true, hub, err, Main.terminal());
        if (textOnly) return llamaAsr(m, audio, a, out, err);
        Path vad = a.has("vad") ? Models.fetch(VAD, Kind.VAD, "transcribe --vad", false, hub, err, Main.terminal()).file("model") : null;
        return whisper(m, vad, audio, a, out, err);
    }

    /** vad is the voice activity detector's file, or null to transcribe the whole of the audio. */
    private static int whisper(Models.Fetched m, Path vad, Audio audio, Args a, PrintStream out, PrintStream err) {
        Options o = a.option("language", null) == null ? Options.DEFAULT : Options.DEFAULT.withLanguage(a.option("language", null));
        if (vad != null) o = o.withVad(WhisperModel.Vad.of(vad.toString()));
        Path model = m.file("model");
        Fit.files(a, "fornax_whisper", m.name(), List.of(model), err);
        err.println("[fornax] loading " + Fmt.name(m.name()));
        long t0 = System.nanoTime();
        try (var stt = new WhisperModel(model.toString(), Alignment.ofFile(model), true)) {
            err.printf("[fornax] loaded in %s%n", Fmt.seconds(secs(t0)));
            long g0 = System.nanoTime();
            var t = stt.transcribe(audio, o);
            double s = secs(g0);
            out.print(a.has("words") ? t.wordsTsv() : t.text().strip() + "\n");
            out.flush();
            err.printf(Locale.ROOT, "[fornax] %s: %s of audio in %s (%.1fx real time), %d words%n", t.language(),
                    Fmt.seconds(audio.seconds()), Fmt.seconds(s), audio.seconds() / s, t.words().size());
        }
        return 0;
    }

    /**
     * Qwen3-ASR or LFM3-Audio, as {@link SpeechRecognition} runs them: each piece of the audio in a chat of its own,
     * asked as the set's recogniser asks, the transcripts joined.
     */
    private static int llamaAsr(Models.Fetched m, Audio audio, Args a, PrintStream out, PrintStream err) {
        Fit.llama(a, m.file("gguf"), m.file("mmproj"), -1, SpeechRecognition.CONTEXT, err);
        err.println("[fornax] loading " + Fmt.name(m.name()));
        long t0 = System.nanoTime();
        try (var asr = new LlamaModel(m.file("gguf").toString(), m.file("mmproj").toString(), -1, SpeechRecognition.CONTEXT)) {
            err.printf("[fornax] loaded in %s%n", Fmt.seconds(secs(t0)));
            long g0 = System.nanoTime();
            SpeechRecognition.Listener told = (piece, pieces, r) -> {
                if (SpeechRecognition.cutShort(r))
                    err.printf("[fornax] warning: the transcript of piece %d of %d may be cut short (%d tokens)%n", piece,
                            pieces, r.generatedTokens());
            };
            var t = SpeechRecognition.transcribe(asr, SpeechRecognition.Recogniser.of(m.set()), audio, a.option("language", null), told);
            double s = secs(g0);
            out.print(t.text() + "\n");
            out.flush();
            int words = t.text().isEmpty() ? 0 : t.text().split("\\s+").length;
            err.printf(Locale.ROOT, "[fornax] %s of audio in %s (%.1fx real time), %d words%s%n", Fmt.seconds(audio.seconds()),
                    Fmt.seconds(s), audio.seconds() / s, words, t.pieces() > 1 ? ", in " + t.pieces() + " pieces" : "");
        }
        return 0;
    }

    /** How a catalogue set that transcribes through llama.cpp is asked: {@link SpeechRecognition.Recogniser#of}. */
    static SpeechRecognition.Recogniser recogniser(String spec) {
        return SpeechRecognition.Recogniser.of(ModelCatalog.byName(spec).orElse(null));
    }

    /** Whether spec is a catalogue set that transcribes through llama.cpp (Qwen3-ASR, LFM3-Audio): text, without word times. */
    static boolean textOnly(String spec) {
        return ModelCatalog.byName(spec).filter(LocalModels::textOnly).isPresent();
    }

    /** Whether spec is a catalogue set that takes a language, as it says in {@link Capability#LANGUAGE} (#691). */
    static boolean takesLanguage(String spec) {
        return ModelCatalog.byName(spec).filter(m -> ModelCatalog.declared(m).contains(Capability.LANGUAGE)).isPresent();
    }

    private static String whisperIds() { return LocalModels.transcriptionIds(false); }

    private static String asrIds() { return LocalModels.transcriptionIds(true); }

    private static double secs(long t) { return (System.nanoTime() - t) / 1e9; }
}
