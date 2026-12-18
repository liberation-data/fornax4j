package org.fornax4j.api;

import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * What a model can do: its traits. Everything that asks "what can this model do?" asks for these, in-process or of a
 * Fornax4j Server, rather than for a model's kind, so a vision-language model is among the chat models and a
 * reranker never is.
 *
 * <p>Each trait that you call through an interface names it ({@link #api()}); {@code TOOLS}, {@code GENERIC_TOOLS} and
 * {@code THINKING} change how you chat with a model, and {@code WORD_TIMES} and {@code LANGUAGE} what a transcription
 * gives and takes, rather than add a way to call it, so they have none.
 *
 * <p>A Fornax4j Server older than a trait doesn't list it, so a trait's absence means "no, or not known" rather than
 * "no".
 */
public enum Capability {
    /** Reads text and answers in text: {@link Chat}. */
    CHAT(Chat.class, "fornax-llama"),
    /** Also reads images in a chat. */
    VISION(null, "fornax-llama"),
    /**
     * Also reads audio in a chat. Declared by Fornax4j's catalogue (its mmproj has an audio encoder), so a model outside
     * it hasn't it.
     */
    AUDIO_INPUT(null, "fornax-llama"),
    /**
     * Calls tools in a chat: its chat template has a tool-call format, or has none and Fornax4j calls them through its
     * generic format ({@link #GENERIC_TOOLS}, listed too). Declared by Fornax4j's catalogue for its models, downloaded
     * or not; read from any other GGUF once it is downloaded, so such a model not downloaded yet hasn't it, whether it
     * can or not. Tools to a model without it are refused, not dropped.
     */
    TOOLS(null, "fornax-llama"),
    /**
     * Calls tools through Fornax4j's generic format, listed with {@link #TOOLS}: its chat template has no tool-call
     * format of its own, so the tools become a JSON schema the reply is held to, a call or an answer. Less than a
     * template's own format: one tool call a turn, the answer given whole at the end rather than streamed, and no
     * response schema in a request with tools.
     */
    GENERIC_TOOLS(null, "fornax-llama"),
    /**
     * Reasons before answering: declared by Fornax4j's catalogue for its models, which leaves it out where a model never
     * thinks, else read from the GGUF's chat template once it is downloaded. Most such templates take thinking on or
     * off, so the model can be told not to; some can't be, such as DeepSeek-R1's distills, whose templates have no
     * switch.
     */
    THINKING(null, "fornax-llama"),
    /** Turns text into vectors: {@link Embedder}. */
    EMBEDDING(Embedder.class, "fornax-llama"),
    /** Scores documents against a query: {@link Reranker}. */
    RERANK(Reranker.class, "fornax-llama"),
    /** Writes down speech: {@link Transcriber}. */
    TRANSCRIPTION(Transcriber.class, "fornax-whisper"),
    /**
     * Times each word it writes down ({@link Transcription#words()}), as well as each segment: a whisper.cpp model (a
     * catalogue Whisper set, or a whisper.cpp file by reference or path), listed with {@link #TRANSCRIPTION}. A model
     * without it, Qwen3-ASR, gives text alone, and a Fornax4j Server refuses it a request for word times. A server
     * older than this trait lists it for none of its models, so its absence means "no, or not known": with such a
     * server only a transcription's words say, and no words is also what a clip with no speech gives.
     */
    WORD_TIMES(null, "fornax-whisper"),
    /**
     * Is told the language spoken ({@link Transcriber#transcribe(float[], int, String)}'s {@code language}), listed
     * with {@link #TRANSCRIPTION}: a whisper.cpp model (a catalogue Whisper set, or a whisper.cpp file by reference or
     * path) and LFM3-Audio's set, whose prompt names it. A model without it, Qwen3-ASR, detects the language itself and
     * refuses any, so a caller that sends one by habit can leave it out for such a model before the call. Which
     * languages a model knows isn't said here: one it doesn't know is refused, as before. A server older than this
     * trait lists it for none of its models, so its absence means "no, or not known".
     */
    LANGUAGE(null, "fornax-whisper"),
    /** Speaks text: {@link Speaker}. */
    SPEECH(Speaker.class, "fornax-tts"),
    /** Draws an image from a prompt: {@link ImageMaker}. */
    IMAGE(ImageMaker.class, "fornax-sd"),
    /**
     * Edits the images it is given, as its prompt says: {@link ImageEditor}. An image set that takes reference images
     * (Qwen-Image-Edit, which needs one, and FLUX.2 [klein], which draws from a prompt alone too); a Fornax4j Server
     * runs it at {@code POST /v1/images/edits}.
     */
    IMAGE_EDIT(ImageEditor.class, "fornax-sd"),
    /**
     * Makes a clip, with sound, from a prompt and, if given, a first or end frame: {@link VideoMaker}. A catalogue video
     * set (LTX-2.5), in-process or on a Fornax4j Server ({@code POST /v1/videos}); needs ffmpeg, where it runs, for the
     * mp4.
     */
    VIDEO(VideoMaker.class, "fornax-sd"),
    /** Makes a song from a style and lyrics: {@link SongMaker}. */
    SONG(SongMaker.class, "fornax-acestep"),
    /** Separates a song into stems: {@link StemSeparator}. */
    STEMS(StemSeparator.class, "fornax-demucs"),
    /**
     * Finds what a text names in an image, a box for each: {@link Detector}. A catalogue detection set (Grounding DINO),
     * in-process through fornax-onnx.
     */
    DETECTION(Detector.class, "fornax-onnx"),
    /** Masks what a box marks in an image. */
    SEGMENTATION(null, null),
    /**
     * Writes out the text in an image of a page, through {@link Chat}: a vision-language model made for it. Declared by
     * Fornax4j's catalogue, not read from a model's files, so a model outside it hasn't it.
     */
    OCR(null, "fornax-llama"),
    /**
     * Translates text between languages, through {@link Chat}: a model made for it. Declared by Fornax4j's catalogue,
     * not read from a model's files, so a model outside it hasn't it.
     */
    TRANSLATION(null, "fornax-llama"),
    /**
     * Chooses among labels, each scored as the model's answer rather than sampled: {@link Decider}. Every chat model
     * llama.cpp runs, in-process or on a Fornax4j Server ({@code POST /v1/decide}); not one jitllm runs.
     */
    DECIDE(Decider.class, "fornax-llama");

    private final Class<?> api;
    private final String module;

    Capability(Class<?> api, String module) {
        this.api = api;
        this.module = module;
    }

    /** The interface you call a model with this trait through, or null for a trait that has none yet. */
    public Class<?> api() { return api; }

    /**
     * The published module (as {@code org.fornax4j:<module>}) whose engine runs a model with this trait in-process:
     * what the error says to add when no local provider has it. Null where no published module runs it yet.
     */
    public String module() { return module; }

    /** From each trait's {@link #api}, so a new trait with an interface is one edit. */
    private static final Map<Class<?>, Capability> BY_API = Arrays.stream(values()).filter(c -> c.api != null)
            .collect(Collectors.toUnmodifiableMap(c -> c.api, c -> c));

    /**
     * The trait a model needs to be used as {@code api}.
     *
     * @throws IllegalArgumentException if {@code api} isn't a capability interface
     */
    public static Capability of(Class<?> api) {
        Capability c = forApi(api);
        if (c == null) throw new IllegalArgumentException(api.getName() + " isn't a capability interface; they are " + BY_API.keySet());
        return c;
    }

    /** {@link #of}, or null for a class that isn't a capability interface. */
    static Capability forApi(Class<?> api) { return BY_API.get(api); }

    /**
     * The trait a server names this way in {@code GET /v1/models}'s {@code capabilities} (lower case), or null for
     * one this version doesn't know, which is left out rather than failing a newer server.
     */
    static Capability fromWire(String name) {
        try { return valueOf(name.toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) { return null; }
    }
}
