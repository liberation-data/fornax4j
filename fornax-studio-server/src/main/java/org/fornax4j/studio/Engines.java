package org.fornax4j.studio;

import org.fornax4j.Audio;
import org.fornax4j.EngineFailure;
import org.fornax4j.acestep.AceStepModel;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.SpeechRecognition;
import org.fornax4j.sd.DiffusionModel;
import org.fornax4j.sd.PromptUpsampler;
import org.fornax4j.sd.VideoGeneration;
import org.fornax4j.sd.Sd;
import org.fornax4j.whisper.Transcript;
import org.fornax4j.whisper.WhisperModel;
import org.fornax4j.whisper.internal.Transcripts;
import org.fornax4j.yue2.Yue2Model;

import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/**
 * The studio's view of each engine: what a pooled model can do, behind an interface, so an engine can be swapped for a
 * stub that does no work on the GPU ({@code -Dfornax.studio.stub=image,song,video}). The real ones are Fornax's own classes,
 * called as an application would call them.
 */
final class Engines {
    private Engines() {}

    /** A loaded chat model. */
    interface Chat extends AutoCloseable {
        /** onPiece streams the answer, onReasoning the model's reasoning apart from it (LlamaModel's chat). */
        LlamaModel.Result chat(List<LlamaModel.Message> messages, LlamaModel.Options options, Consumer<String> onPiece,
                               Consumer<String> onReasoning);

        String chatJson(String requestJson, Consumer<String> onContent);

        @Override void close();
    }

    /** A loaded image model. onStep gets (step, steps, seconds per step). */
    interface Painter extends AutoCloseable {
        BufferedImage paint(DiffusionModel.Request request, StepSink onStep);

        @Override void close();
    }

    interface StepSink { void step(int step, int steps, float seconds); }

    /** A loaded song model: ACE-Step or YuE2, each taking its engine's own JSON request. */
    interface Singer extends AutoCloseable {
        Song sing(String requestJson);

        @Override void close();
    }

    /** A song made: the audio, the request as the engine resolved it, and the ABC score YuE2 composes first (or null). */
    record Song(Audio audio, String resolvedRequestJson, String score) {}

    /** A loaded video model (LTX-2.5). onStep gets each sampling step, of the draft and then of the refine. */
    interface Filmmaker extends AutoCloseable {
        DiffusionModel.Video film(DiffusionModel.VideoRequest request, StepSink onStep);

        @Override void close();
    }

    /**
     * A loaded vision language model: an OpenAI-style request through {@link LlamaModel#chatJson(String, List, Consumer)},
     * in which {"type": "image", "index": i} parts stand for the images; "json_schema" constrains the reply.
     */
    interface Seer extends AutoCloseable {
        String look(String requestJson, List<LlamaModel.Image> images, Consumer<String> onContent);

        @Override void close();
    }

    /**
     * A vision model loaded with its projector, which answers chat as well as images: a chat model of the same GGUF is
     * lent it while it is loaded, rather than loading the weights a second time (#991).
     */
    interface SeerAndChat extends Seer, Chat {
        @Override void close();
    }

    /**
     * A loaded speech-to-text model: Whisper, which times each word, or Qwen3-ASR or LFM3-Audio, which give text alone
     * (words null). language is the one spoken, or null to detect it (Whisper's, and LFM3-Audio's by its name; Qwen3-ASR
     * always detects it). onProgress gets the
     * percent done, and stops the transcription by throwing.
     */
    interface Scribe extends AutoCloseable {
        Heard transcribe(Audio audio, String language, IntConsumer onProgress);

        /**
         * About what transcribing {@code audio} takes beside the model, which the studio holds against its budget while
         * it runs (#670), as a server does (#460): Whisper's copies of the audio and its spectrogram. 0 for a
         * model whose memory isn't counted: Qwen3-ASR and LFM3-Audio hear a piece at a time, as on a server, and a stub
         * makes no copies.
         */
        default long workingBytes(Audio audio) { return 0; }

        @Override void close();
    }

    /**
     * What a Scribe heard: the text, the language (null when the model doesn't say), each word, or null for none, and
     * whether the text may be cut short (a piece of Qwen3-ASR's; never Whisper's).
     */
    record Heard(String text, String language, List<Transcript.Word> words, boolean cutShort) {}

    // ---- the real engines ----

    static Chat llama(Catalog.Model m, int contextSize) {
        var llm = new LlamaModel(m.path("gguf").toString(), -1, contextSize);
        return new Chat() {
            @Override public LlamaModel.Result chat(List<LlamaModel.Message> messages, LlamaModel.Options o, Consumer<String> onPiece,
                                                    Consumer<String> onReasoning) {
                try { return llm.chat(messages, o, onPiece, onReasoning); }
                catch (IllegalStateException e) { throw EngineFailure.typed(e); }
            }

            @Override public String chatJson(String requestJson, Consumer<String> onContent) {
                try { return llm.chatJson(requestJson, onContent); }
                catch (IllegalStateException e) { throw EngineFailure.typed(e); }
            }

            @Override public void close() { llm.close(); }
        };
    }

    /** A vision model with its mmproj, as {@code new LlamaModel(gguf, mmproj)} loads it; it answers chat too, as {@link #llama} does. */
    static SeerAndChat vision(Catalog.Model m, int contextSize) {
        var llm = new LlamaModel(m.path("gguf").toString(), m.path("mmproj").toString(), -1, contextSize);
        return new SeerAndChat() {
            @Override public String look(String requestJson, List<LlamaModel.Image> images, Consumer<String> onContent) {
                try { return llm.chatJson(requestJson, images, onContent); }
                catch (IllegalStateException e) { throw EngineFailure.typed(e); }
            }

            @Override public LlamaModel.Result chat(List<LlamaModel.Message> messages, LlamaModel.Options o, Consumer<String> onPiece,
                                                    Consumer<String> onReasoning) {
                try { return llm.chat(messages, o, onPiece, onReasoning); }
                catch (IllegalStateException e) { throw EngineFailure.typed(e); }
            }

            @Override public String chatJson(String requestJson, Consumer<String> onContent) {
                try { return llm.chatJson(requestJson, onContent); }
                catch (IllegalStateException e) { throw EngineFailure.typed(e); }
            }

            @Override public void close() { llm.close(); }
        };
    }

    /** Whisper, with the DTW alignment heads of whisper.cpp's own files (word times within a frame or two), as fornax transcribe loads it. */
    static Scribe whisper(Catalog.Model m) {
        Path file = m.path("model");
        var model = new WhisperModel(file.toString(), WhisperModel.Alignment.ofFile(file), true);
        return new Scribe() {
            @Override public Heard transcribe(Audio audio, String language, IntConsumer onProgress) {
                var t = model.transcribe(audio, WhisperModel.Options.DEFAULT.withLanguage(language), new WhisperModel.Listener() {
                    @Override public void progress(int percent) { onProgress.accept(percent); }
                });
                return new Heard(t.text().strip(), t.language(), t.words(), false);
            }

            @Override public long workingBytes(Audio audio) { return Transcripts.workingBytes(audio); }

            @Override public void close() { model.close(); }
        };
    }

    /**
     * Qwen3-ASR or LFM3-Audio with its audio mmproj, as {@link SpeechRecognition} runs it (and fornax transcribe): text
     * alone, a piece at a time, each asked as the set's {@link SpeechRecognition.Recogniser} asks.
     */
    static Scribe qwen3Asr(Catalog.Model m) {
        var llm = new LlamaModel(m.path("gguf").toString(), m.path("mmproj").toString(), -1, SpeechRecognition.CONTEXT);
        var recogniser = SpeechRecognition.Recogniser.of(ModelCatalog.byName(m.id()).orElse(null));
        return new Scribe() {
            @Override public Heard transcribe(Audio audio, String language, IntConsumer onProgress) {
                var pieces = SpeechRecognition.pieces(audio, llm.audioSampleRate());
                return hearPieces(pieces, (piece, token) -> llm.chat(
                        recogniser.ask(piece, language), SpeechRecognition.OPTIONS, t -> token.run()), recogniser.spoken(language), onProgress);
            }

            @Override public void close() { llm.close(); }
        };
    }

    /**
     * What Qwen3-ASR or LFM3-Audio heard in the pieces, each asked with {@code ask}, which runs its second argument at
     * each token: the percent is said again then, so a caller that throws (its page has gone) stops a piece part-way.
     * {@code language} is the one asked for, said back as the language heard, or null.
     */
    private static Heard hearPieces(List<Audio> pieces, BiFunction<Audio, Runnable, LlamaModel.Result> ask, String language,
                                    IntConsumer onProgress) {
        int[] percent = {0};
        boolean[] cut = {false};
        var t = SpeechRecognition.transcribe(pieces, piece -> ask.apply(piece, () -> onProgress.accept(percent[0])), (piece, n, r) -> {
            cut[0] |= SpeechRecognition.cutShort(r);
            onProgress.accept(percent[0] = piece * 100 / n);
        });
        return new Heard(t.text(), language, null, cut[0]);
    }

    private static final ThreadLocal<StepSink> STEPS = new ThreadLocal<>();

    /**
     * fornax-sd's progress sink ({@link DiffusionModel#onProgress}) is process-wide, so two models generating at once (an
     * image and a video) would share one sink. It is called on the thread generating, as a blocking Fornax call runs on its caller's: each
     * run's steps go to the sink that thread set with {@link #stepping}.
     */
    static final Sd.ProgressSink PROGRESS = (s, n, t) -> {
        StepSink sink = STEPS.get();
        if (sink != null) sink.step(s, n, t);
    };

    static <T> T stepping(StepSink onStep, Supplier<T> run) {
        STEPS.set(onStep);
        try { return run.get(); } finally { STEPS.remove(); }
    }

    static Painter diffusion(Catalog.Model m) {
        var cfg = DiffusionModel.Config.builder()
                .diffusionModel(m.path("diffusion_model").toString())
                .vae(m.path("vae").toString())
                .llm(m.path("llm").toString())
                .build();
        var model = new DiffusionModel(cfg);
        DiffusionModel.onProgress(PROGRESS);
        return new Painter() {
            @Override public BufferedImage paint(DiffusionModel.Request r, StepSink onStep) {
                return stepping(onStep, () -> model.generate(r).get(0));
            }

            @Override public void close() { model.close(); }
        };
    }

    static Singer aceStep(Catalog.Model m) {
        var lm = m.path("lm");
        var model = new AceStepModel(lm == null ? null : lm.toString(), m.path("text_encoder").toString(),
                m.path("dit").toString(), m.path("vae").toString(), true);
        return new Singer() {
            @Override public Song sing(String requestJson) {
                var r = model.generate(requestJson);
                return new Song(r.audio(), r.resolvedRequestJson(), null);
            }

            @Override public void close() { model.close(); }
        };
    }

    /** As Yue2Song loads it: kept loaded, the engine's own sequence limit. */
    static Singer yue2(Catalog.Model m) {
        var model = new Yue2Model(m.path("model").toString(), m.path("vae").toString(), true, 0);
        return new Singer() {
            @Override public Song sing(String requestJson) {
                var r = model.generate(requestJson);
                return new Song(r.audio(), r.resolvedRequestJson(), r.abcScore());
            }

            @Override public void close() { model.close(); }
        };
    }

    /**
     * LTX-2.5, as fornax-sd's video recipe loads it ({@link VideoGeneration#config}); without an audio_vae part (a silent
     * variant, {@link Studio#silent}) it makes video alone.
     */
    static Filmmaker ltx(Catalog.Model m) {
        var model = new DiffusionModel(VideoGeneration.config(m::path));
        DiffusionModel.onProgress(PROGRESS);
        return new Filmmaker() {
            @Override public DiffusionModel.Video film(DiffusionModel.VideoRequest r, StepSink onStep) {
                return stepping(onStep, () -> model.generateVideo(r));
            }

            @Override public void close() { model.close(); }
        };
    }

    // ---- stubs: the same calls, answered without loading a thing ----

    /**
     * Echoes the last user message back a word at a time. Each chat's frequency penalty goes to {@code asked} (null where
     * it was asked with none), as a server's stub records the chats it is sent: so a test sees what an engine here is
     * asked with, schema or tools and all, which its text doesn't say.
     */
    static Chat stubChat(Consumer<Double> asked) {
        return new Chat() {
            @Override public LlamaModel.Result chat(List<LlamaModel.Message> messages, LlamaModel.Options o, Consumer<String> onPiece,
                                                    Consumer<String> onReasoning) {
                asked.accept(o.frequencyPenalty());
                String reasoning = o.thinking() ? "(stub) Thinking it over." : "";   // a thinking model's, apart from the answer
                if (!reasoning.isEmpty() && onReasoning != null) onReasoning.accept(reasoning);
                String last = messages.isEmpty() ? "" : messages.getLast().content();
                String text = "(stub) You said: " + last + (o.thinking() ? "" : " (thinking off)");
                int n = 0;
                for (String w : text.split("(?<= )")) {
                    pause(20);
                    if (onPiece != null) onPiece.accept(w);
                    n++;
                }
                return new LlamaModel.Result(text, last.length() / 4, n, reasoning);
            }

            @Override public String chatJson(String requestJson, Consumer<String> onContent) {
                asked.accept(penalty(Json.object(requestJson)));
                String text = "(stub) No tools were called.";
                if (onContent != null) onContent.accept(text);
                return Json.write(Json.obj("message", Json.obj("role", "assistant", "content", text),
                        "finish_reason", "stop", "usage", Json.obj("prompt_tokens", 0L, "completion_tokens", 6L)));
            }

            @Override public void close() {}
        };
    }

    /** A chatJson request's {@code frequency_penalty}; null for none. */
    private static Double penalty(Map<String, Object> req) {
        return req.get("frequency_penalty") instanceof Number n ? n.doubleValue() : null;
    }

    /**
     * Says what it was shown a word at a time; asked for a JSON schema, it answers with the schema's shape filled with
     * placeholders (a box of four numbers where a schema asks for one); asked with thinking off, it says so, in its text
     * placeholders too; asked with a frequency penalty other than 0, its text says which. Each chat's penalty goes to
     * {@code asked}, as {@link #stubChat}'s.
     */
    static SeerAndChat stubSeer(Consumer<Double> asked) {
        Chat chat = stubChat(asked);
        return new SeerAndChat() {
            @Override public LlamaModel.Result chat(List<LlamaModel.Message> messages, LlamaModel.Options o, Consumer<String> onPiece,
                                                    Consumer<String> onReasoning) {
                return chat.chat(messages, o, onPiece, onReasoning);
            }

            @Override public String chatJson(String requestJson, Consumer<String> onContent) { return chat.chatJson(requestJson, onContent); }

            @Override public String look(String requestJson, List<LlamaModel.Image> images, Consumer<String> onContent) {
                Map<String, Object> req = Json.object(requestJson);
                Double penalty = penalty(req);
                asked.accept(penalty);
                boolean off = Boolean.FALSE.equals(req.get("enable_thinking"));
                String text = req.get("json_schema") instanceof Map<?, ?> schema
                        ? Json.write(placeholder(schema)).replace("\"(stub)\"", off ? "\"(stub, thinking off)\"" : "\"(stub)\"")
                        : "(stub) An image of " + images.stream().map(i -> i.width() + "×" + i.height()).toList() + " was shown"
                          + (off ? ", thinking off" : "")
                          + (penalty != null && penalty != 0 ? ", frequency penalty " + penalty : "") + ".";
                int n = 0;
                for (String w : text.split("(?<=[ ,])")) {
                    pause(15);
                    if (onContent != null) onContent.accept(w);
                    n++;
                }
                return Json.write(Json.obj("message", Json.obj("role", "assistant", "content", text),
                        "finish_reason", "stop", "usage", Json.obj("prompt_tokens", 100L, "completion_tokens", (long) n)));
            }

            @Override public void close() {}
        };
    }

    /** A value of a JSON schema's shape: "(stub)", 1, true; arrays of one item; four numbers for a box. */
    static Object placeholder(Map<?, ?> schema) {
        Object type = schema.get("type");
        if (schema.get("enum") instanceof List<?> options && !options.isEmpty()) return options.getFirst();
        if ("object".equals(type) || schema.get("properties") instanceof Map<?, ?>) {
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            if (schema.get("properties") instanceof Map<?, ?> props) {
                for (var e : props.entrySet()) {
                    out.put(e.getKey().toString(), e.getValue() instanceof Map<?, ?> sub ? placeholder(sub) : null);
                }
            }
            return out;
        }
        if ("array".equals(type)) {
            var items = schema.get("items") instanceof Map<?, ?> i ? i : Map.of();
            if (schema.get("minItems") instanceof Number min && min.intValue() == 4 && !"object".equals(items.get("type"))) {
                return List.of(250L, 250L, 500L, 500L);
            }
            return List.of(placeholder(items));
        }
        if ("number".equals(type) || "integer".equals(type)) return 1L;
        if ("boolean".equals(type)) return true;
        return "(stub)";
    }

    /**
     * Says how long the audio was, a sentence a piece: with words (Whisper's), the whole of it, in ten steps of 10 ms an
     * audio second, each word timed to its second and the language given or "en"; without (Qwen3-ASR's), in the pieces
     * {@link SpeechRecognition} cuts it into, 50 ms each, a piece that starts at full scale taking every token (cut short).
     */
    static Scribe stubScribe(boolean words) {
        return new Scribe() {
            @Override public Heard transcribe(Audio audio, String language, IntConsumer onProgress) {
                if (!words) {
                    return hearPieces(SpeechRecognition.pieces(audio, 16000), (piece, token) -> {   // Qwen3-ASR's encoder's rate
                        pause(50);
                        String said = stubHeard(piece);
                        return new LlamaModel.Result(said, 0, piece.left()[0] > 0.99f ? SpeechRecognition.OPTIONS.maxTokens() : said.split(" ").length);
                    }, language, onProgress);
                }
                for (int percent = 10; percent <= 100; percent += 10) {   // whisper.cpp says it a stretch of the audio at a time
                    pause((long) (audio.seconds() * 10));
                    onProgress.accept(percent);
                }
                String text = stubHeard(audio);
                List<Transcript.Word> timed = new ArrayList<>();
                String[] w = text.split(" ");
                for (int i = 0; i < w.length; i++) timed.add(new Transcript.Word(i, i + 1, " " + w[i], 1f));
                return new Heard(text, language == null ? "en" : language, timed, false);
            }

            @Override public void close() {}
        };
    }

    private static String stubHeard(Audio audio) { return String.format(Locale.ROOT, "(stub) %.1f seconds of audio.", audio.seconds()); }

    /**
     * A prompt upsampler that loads nothing and holds no memory: its caption is the user turn's text marked as a
     * stub's, so a page run with image models stubbed shows a revised prompt it can tell from the request.
     */
    static PromptUpsampler.Loader stubUpsampler() {
        return new PromptUpsampler.Loader() {
            @Override public PromptUpsampler.Model load(Path gguf, Path mmproj) {
                return new PromptUpsampler.Model() {
                    @Override public String chatJson(String requestJson, List<BufferedImage> images) {
                        Object user = Json.get(Json.parse(requestJson), "messages", 1, "content");
                        String text = user instanceof String s ? s : String.valueOf(user instanceof List<?> parts
                                ? Json.get(parts.getLast(), "text") : "");
                        return Json.write(Json.obj("message", Json.obj("content", "(stub) " + text.strip())));
                    }

                    @Override public void close() {}
                };
            }

            @Override public long bytes(Path gguf, Path mmproj) { return 0; }
        };
    }

    /** Takes a moment per step, then paints a gradient with the prompt on it, marked as a stub. */
    static Painter stubPainter() {
        return new Painter() {
            @Override public BufferedImage paint(DiffusionModel.Request r, StepSink onStep) {
                for (int s = 1; s <= r.steps(); s++) {
                    pause(120);
                    onStep.step(s, r.steps(), 0.12f);
                }
                var img = new BufferedImage(r.width(), r.height(), BufferedImage.TYPE_INT_RGB);
                var g = img.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                float hue = Math.floorMod(r.seed(), 360) / 360f;
                g.setPaint(new GradientPaint(0, 0, Color.getHSBColor(hue, 0.65f, 0.95f), r.width(), r.height(),
                        Color.getHSBColor((hue + 0.12f) % 1f, 0.8f, 0.25f)));
                g.fillRect(0, 0, r.width(), r.height());
                g.setColor(new Color(255, 255, 255, 230));
                g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, Math.max(14, r.width() / 14)));
                g.drawString("STUB", r.width() / 16, r.height() / 6);
                g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, Math.max(10, r.width() / 32)));
                int y = r.height() / 6 + r.width() / 12, lineH = Math.max(12, r.width() / 26);
                StringBuilder line = new StringBuilder();
                for (String w : r.prompt().split("\\s+")) {
                    if (line.length() + w.length() > 34) {
                        g.drawString(line.toString(), r.width() / 16, y);
                        y += lineH;
                        line.setLength(0);
                    }
                    line.append(w).append(' ');
                }
                g.drawString(line.toString(), r.width() / 16, y);
                // the reference images, small along the bottom, so a test or a screenshot sees they reached the engine
                int side = r.width() / 5, x = r.width() / 16;
                for (BufferedImage ref : r.refImages()) {
                    g.drawImage(ref, x, r.height() - side - r.height() / 16, side, side, null);
                    x += side + r.width() / 32;
                }
                g.dispose();
                return img;
            }

            @Override public void close() {}
        };
    }

    /** A plain tune (a major arpeggio, as long as the request asks, up to 20 s), after a short pause. */
    static Singer stubSinger() {
        return new Singer() {
            @Override public Song sing(String requestJson) {
                Map<String, Object> req = Json.object(requestJson);
                double seconds = Math.min(20, Math.max(1, Json.dbl(req, "duration", 10)));
                pause(800);
                int rate = 48000, n = (int) (seconds * rate);
                float[] l = new float[n], r = new float[n];
                double[] notes = {261.63, 329.63, 392.00, 523.25, 392.00, 329.63};
                double beat = 60.0 / Math.max(40, Json.dbl(req, "bpm", 96));
                for (int i = 0; i < n; i++) {
                    double t = i / (double) rate, inBeat = t % beat;
                    double f = notes[(int) (t / beat) % notes.length];
                    double env = Math.exp(-3 * inBeat / beat);
                    float v = (float) (0.25 * env * Math.sin(2 * Math.PI * f * t));
                    l[i] = v;
                    r[i] = v * 0.8f;
                }
                req.put("stub", true);
                // YuE2's requests have a style (ACE-Step's a caption), and YuE2 writes a score before it sings.
                String score = req.containsKey("style") ? "X:1\nT:(stub)\nM:4/4\nL:1/8\nK:C\n|: C E G c G E :|\n" : null;
                return new Song(new Audio(l, r, rate), Json.write(req), score);
            }

            @Override public void close() {}
        };
    }

    /**
     * A step at a time, as the request's schedule has them (its sigmas, then the refine's), then frames of a colour that
     * turns over the clip, marked as a stub, at twice the size when the request refines; a tone under them with audio.
     * It fails on a first or end frame that isn't the clip's size (in LTX's multiples of 32), which an engine would scale.
     */
    static Filmmaker stubFilmmaker(boolean audio) {
        return new Filmmaker() {
            @Override public DiffusionModel.Video film(DiffusionModel.VideoRequest r, StepSink onStep) {
                var x = r.extra();
                int draft = x.get("sample.sigmas") instanceof float[] s ? s.length - 1 : r.steps();
                boolean hires = Boolean.TRUE.equals(x.get("hires.enabled"));
                int refine = !hires ? 0 : x.get("hires.sigmas") instanceof float[] s ? s.length - 1 : 3;
                for (int s = 1; s <= draft; s++) { pause(60); onStep.step(s, draft, 0.06f); }
                for (int s = 1; s <= refine; s++) { pause(60); onStep.step(s, refine, 0.06f); }
                int w = hires ? r.width() * 2 : r.width(), h = hires ? r.height() * 2 : r.height();
                int k = hires ? 2 : 1, fw = (r.width() + 16) / 32 * 32 * k, fh = (r.height() + 16) / 32 * 32 * k;
                atClipSize("first", r.initImage(), fw, fh);
                atClipSize("end", r.endImage(), fw, fh);
                List<BufferedImage> frames = new ArrayList<>();
                for (int i = 0; i < r.frames(); i++) {
                    var img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
                    var g = img.createGraphics();
                    g.setColor(Color.getHSBColor((Math.floorMod(r.seed(), 360) / 360f + i / (float) r.frames()) % 1f, 0.6f, 0.8f));
                    g.fillRect(0, 0, w, h);
                    g.setColor(Color.WHITE);
                    g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, Math.max(14, w / 14)));
                    g.drawString("STUB " + (i + 1), w / 16, h / 4);
                    g.dispose();
                    frames.add(img);
                }
                Audio sound = null;
                if (audio) {
                    int rate = 48000, n = (int) ((double) r.frames() / r.fps() * rate);
                    float[] l = new float[n], rr = new float[n];
                    for (int i = 0; i < n; i++) l[i] = rr[i] = (float) (0.2 * Math.sin(2 * Math.PI * 440 * i / (double) rate));
                    sound = new Audio(l, rr, rate);
                }
                return new DiffusionModel.Video(frames, r.fps(), sound);
            }

            @Override public void close() {}
        };
    }

    /** The stub's check of a first or end frame: at the clip's size, or none. */
    private static void atClipSize(String which, BufferedImage frame, int width, int height) {
        if (frame != null && (frame.getWidth() != width || frame.getHeight() != height))
            throw new IllegalArgumentException("(stub) the " + which + " frame is " + frame.getWidth() + "x"
                    + frame.getHeight() + ", not " + width + "x" + height);
    }

    private static void pause(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
