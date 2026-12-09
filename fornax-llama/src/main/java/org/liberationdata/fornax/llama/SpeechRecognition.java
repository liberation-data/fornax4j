package org.liberationdata.fornax.llama;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.llama.LlamaModel.Message;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Speech to text with Qwen3-ASR ({@link LlamaModel.Weights#QWEN3_ASR_0_6B}) or LFM3-Audio
 * ({@link LlamaModel.Weights#LFM3_AUDIO}) through {@link LlamaModel}, as {@code fornax transcribe} and Fornax Studio run
 * it, so the two ask the same thing, within the same limits: the prompt (each model's own, its {@link Recogniser}), the
 * context to load the model with, the longest piece of audio it hears at once, and long audio cut at pauses with the
 * pieces' transcripts joined. Text alone: neither times words.
 */
public final class SpeechRecognition {
    private SpeechRecognition() {}

    /** What Qwen3-ASR is asked, as llama-server's transcription endpoint asks it ({@link Recogniser#DEFAULT}). */
    public static final String ASK = "Transcribe audio to text";

    /**
     * How a model is asked for a piece's transcript, and what the piece needs before it: llama.cpp's
     * {@code common_chat_get_asr_prompt}, for the models the catalogue offers. A property of the weights
     * ({@link LlamaModel.Weights#recogniser()}), as the model decides it, not of who asks.
     */
    public enum Recogniser {
        /**
         * {@link #ASK} after the audio in the user turn, with no system turn; the model detects the language itself.
         * Qwen3-ASR's, and what llama.cpp asks a model with no prompt of its own.
         */
        DEFAULT(0, false),
        /**
         * LFM3-Audio's: the system turn {@code "Perform ASR."}, or {@code "Perform ASR in German."} for a language, and
         * the audio alone in the user turn. Each piece gets 0.5 s of silence before it: its streaming encoder drops the
         * first word without it ("quick" went missing from "The quick brown fox", #607).
         */
        LFM3(0.5, true);

        private final double leadInSeconds;
        private final boolean takesLanguage;

        Recogniser(double leadInSeconds, boolean takesLanguage) {
            this.leadInSeconds = leadInSeconds;
            this.takesLanguage = takesLanguage;
        }

        /**
         * The silence put before each piece, in seconds; 0 for none. A time read from the padded piece is this much
         * later than in the audio given, so subtract it from any.
         */
        public double leadInSeconds() { return leadInSeconds; }

        /** Whether the prompt can name the language spoken: else the model detects it itself, and takes none. */
        public boolean takesLanguage() { return takesLanguage; }

        /**
         * The languages the prompt can name, code to name ({@code "de"} to {@code "German"}), in order of name: empty
         * for a recogniser that doesn't {@link #takesLanguage}. For a choice a person makes, as Studio's Transcribe offers.
         */
        public Map<String, String> languages() {
            if (!takesLanguage) return Map.of();
            return Collections.unmodifiableMap(LFM3_LANGUAGES.entrySet().stream().sorted(Map.Entry.comparingByValue())
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a, LinkedHashMap::new)));
        }

        /**
         * The chat that asks for the piece's transcript, the piece with its {@link #leadIn}.
         *
         * @param language the language spoken, a code ({@code "de"}) or a name ({@code "German"}), or null (or "auto") to leave
         *                 it to the model
         * @throws IllegalArgumentException as {@link #spoken} does: for a language, from a recogniser that doesn't
         *         {@link #takesLanguage}, and for one the model doesn't know
         */
        public List<Message> ask(Audio piece, String language) {
            language = spoken(language);
            Audio heard = leadIn(piece);
            return switch (this) {
                case DEFAULT -> List.of(Message.user(ASK, heard));
                case LFM3 -> List.of(
                        Message.system(language == null ? "Perform ASR." : "Perform ASR in " + language + "."),
                        Message.user("", heard));
            };
        }

        /**
         * The language to ask for, or null to leave it to the model: blank and "auto" (any case) are none, as Whisper and
         * Studio read them; else a code ({@code "de"}, {@code "en-US"}: its region ignored) or a name ({@code "German"})
         * the prompt knows, in any case, as the name {@link #ask} puts in it.
         *
         * @throws IllegalArgumentException for a language, from a recogniser that doesn't {@link #takesLanguage}, and for
         *         one the model doesn't know
         */
        public String spoken(String language) {
            if (language == null || language.isBlank() || "auto".equalsIgnoreCase(language.strip())) return null;
            language = language.strip();
            if (!takesLanguage)
                throw new IllegalArgumentException("this model detects the language itself and takes none, not " + language);
            String name = languageName(language);
            if (name == null)
                throw new IllegalArgumentException("this model doesn't know the language " + language + ": it knows "
                        + String.join(", ", new TreeSet<>(LFM3_LANGUAGES.values())));
            return name;
        }

        /** The piece with {@link #leadInSeconds} of silence before it, at its own rate; the piece itself for none. */
        public Audio leadIn(Audio piece) {
            int n = (int) Math.round(leadInSeconds * piece.sampleRate());
            if (n == 0) return piece;
            float[] left = new float[n + piece.left().length], right = new float[n + piece.right().length];
            System.arraycopy(piece.left(), 0, left, n, piece.left().length);
            System.arraycopy(piece.right(), 0, right, n, piece.right().length);
            return new Audio(left, right, piece.sampleRate());
        }

        /**
         * A catalogue transcription set's: its GGUF's {@link LlamaModel.Weights#recogniser()}, or {@link #DEFAULT} for
         * a set no weights name (or null).
         */
        public static Recogniser of(ModelSet set) {
            if (set == null) return DEFAULT;
            var gguf = set.part("gguf").map(ModelSet.Part::primary).orElse(null);
            if (gguf == null) return DEFAULT;
            return Arrays.stream(LlamaModel.Weights.values())
                    .filter(w -> w.repo.equals(gguf.repo()) && w.modelFile.equals(gguf.file()))
                    .map(LlamaModel.Weights::recogniser).findFirst().orElse(DEFAULT);
        }
    }

    /**
     * The catalogue's transcription sets that take a language ("whisper-large-v3-turbo, whisper-base.en,
     * lfm3-audio-asr"): those it declares {@link Capability#LANGUAGE} for, Whisper's and those whose {@link Recogniser}
     * {@link Recogniser#takesLanguage} (kept equal by a test); for a refusal that names what to use instead.
     */
    public static String languageIds() {
        return String.join(", ", ModelCatalog.of(ModelSet.Kind.TRANSCRIPTION).stream()
                .filter(m -> ModelCatalog.declared(m).contains(Capability.LANGUAGE)).map(ModelSet::id).toList());
    }

    /** LFM3-Audio's languages by code, as llama.cpp's {@code lfm3_language_name} names them in its prompt. */
    private static final Map<String, String> LFM3_LANGUAGES = Map.ofEntries(
            Map.entry("ar", "Arabic"), Map.entry("da", "Danish"), Map.entry("de", "German"), Map.entry("el", "Greek"),
            Map.entry("en", "English"), Map.entry("es", "Spanish"), Map.entry("fi", "Finnish"), Map.entry("fr", "French"),
            Map.entry("he", "Hebrew"), Map.entry("it", "Italian"), Map.entry("ja", "Japanese"), Map.entry("ko", "Korean"),
            Map.entry("nl", "Dutch"), Map.entry("pl", "Polish"), Map.entry("pt", "Portuguese"), Map.entry("sv", "Swedish"),
            Map.entry("tr", "Turkish"), Map.entry("zh", "Chinese"));

    /**
     * A language's name in LFM3-Audio's prompt: from its code ("de" or "de-AT" is "German") or its name, ignoring case; null
     * for one it doesn't know.
     */
    static String languageName(String language) {
        String l = language.strip().toLowerCase(Locale.ROOT);
        String name = LFM3_LANGUAGES.get(l.split("[-_]", 2)[0]);
        if (name != null) return name;
        return LFM3_LANGUAGES.values().stream().filter(n -> n.equalsIgnoreCase(l)).findFirst().orElse(null);
    }

    /**
     * The longest piece Qwen3-ASR hears at once. It takes a whole clip into its context, at 13 tokens a second, and
     * writes the transcript into the same context: 240 s is 3120 tokens of audio and, at speech's 3 to 4 tokens a second,
     * under 1000 of transcript, well inside {@link #CONTEXT}. Longer audio is cut at pauses ({@link Audio#splitAtPauses})
     * and the pieces' transcripts joined.
     */
    public static final double PIECE_SECONDS = 240;
    /** The context to load the model with: {@code new LlamaModel(gguf, mmproj, -1, CONTEXT)}. */
    public static final int CONTEXT = 8192;
    /**
     * Less audio than this has nothing in it to hear. Qwen3-ASR's preprocessor refuses no samples at all, so such audio
     * gets the empty transcript Whisper gives it (whisper.cpp skips input under 100 ms); a caller can check it before
     * loading the model.
     */
    public static final double MIN_SECONDS = 0.1;
    /** Greedy, as its model card runs it, with room for a piece's transcript and to spare. */
    public static final LlamaModel.Options OPTIONS = LlamaModel.Options.DEFAULT.withTemperature(0).withMaxTokens(2048);

    /** Hears about each piece once it is transcribed: its number (from 1), how many there are, and the model's result. */
    public interface Listener {
        void piece(int piece, int pieces, LlamaModel.Result result);
    }

    /** What was heard: the pieces' transcripts, stripped and joined by a space (the empty ones left out), and how many pieces. */
    public record Transcript(String text, int pieces) {}

    /** Whether the audio is too short to hear anything in ({@link #MIN_SECONDS}): its transcript is empty. */
    public static boolean tooShort(Audio audio) { return !(audio.seconds() >= MIN_SECONDS); }

    /**
     * The audio's transcript, from a model loaded with Qwen3-ASR's audio mmproj, asked as {@link Recogniser#DEFAULT}:
     * {@link #transcribe(LlamaModel, Recogniser, Audio, String, Listener)} with no language.
     */
    public static Transcript transcribe(LlamaModel asr, Audio audio, Listener listener) {
        return transcribe(asr, Recogniser.DEFAULT, audio, null, listener);
    }

    /**
     * The audio's transcript, from a model loaded with its audio mmproj: each piece (see {@link #pieces}) in a chat of
     * its own, asked as the model's recogniser asks ({@link Recogniser#ask}). Audio {@link #tooShort} is the empty
     * transcript, in no pieces, without asking the model.
     *
     * @param language the language spoken, or null to leave it to the model; only for a recogniser that
     *                 {@link Recogniser#takesLanguage}
     * @param listener told about each piece, or null
     * @throws IllegalArgumentException for a language the recogniser doesn't take, before the model is asked
     */
    public static Transcript transcribe(LlamaModel asr, Recogniser recogniser, Audio audio, String language, Listener listener) {
        String spoken = recogniser.spoken(language);   // before anything is heard, audio too short too
        if (tooShort(audio)) return new Transcript("", 0);
        return transcribe(pieces(audio, asr.audioSampleRate()), piece -> asr.chat(recogniser.ask(piece, spoken), OPTIONS), listener);
    }

    /**
     * The pieces' transcripts joined, each piece heard by {@code hear}: for a caller with its own way to ask the model (a
     * pooled one, or a stand-in for it in a test).
     */
    public static Transcript transcribe(List<Audio> pieces, Function<Audio, LlamaModel.Result> hear, Listener listener) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < pieces.size(); i++) {
            LlamaModel.Result r = hear.apply(pieces.get(i));
            String said = r.text().strip();
            if (!said.isEmpty()) text.append(text.isEmpty() ? "" : " ").append(said);
            if (listener != null) listener.piece(i + 1, pieces.size(), r);
        }
        return new Transcript(text.toString(), pieces.size());
    }

    /**
     * The audio as Qwen3-ASR hears it: mono, at its encoder's sample rate ({@link LlamaModel#audioSampleRate()}), so the
     * pieces cost no more than that, in pieces of at most {@link #PIECE_SECONDS}, cut at pauses.
     */
    public static List<Audio> pieces(Audio audio, int sampleRate) {
        float[] mono = audio.sampleRate() == sampleRate ? audio.mono() : Audio.resample(audio.mono(), audio.sampleRate(), sampleRate);
        return new Audio(mono, mono, sampleRate).splitAtPauses(PIECE_SECONDS);
    }

    /** Whether the result's transcript may be cut short: it took every token {@link #OPTIONS} allows. */
    public static boolean cutShort(LlamaModel.Result result) { return result.generatedTokens() >= OPTIONS.maxTokens(); }
}
