package org.fornax4j.sd;

import org.fornax4j.Json;
import org.fornax4j.ModelPool;
import org.fornax4j.UnknownModelException;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelStatus;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.LlamaProvider;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * FLUX 3 Image Klein's prompt upsampler (#773): Black Forest Labs' {@code flux-3-image-klein-pup}, a vision-language
 * model that rewrites a short request, and the reference images of an edit, into the detailed caption the image model
 * was trained on. Its card asks for it with every prompt; this class asks it the way Black Forest Labs' own inference
 * code does ({@code flux3/pup.py}), so a caption here is the one theirs would give:
 * <ul>
 *   <li>the system prompt the model was trained with, from the {@code system_prompts.json} its repo ships:
 *       {@code t2i} to draw from the request alone, {@code i2i} with references (box layouts, {@code *_bbox}, aren't
 *       done here);</li>
 *   <li>for an edit, the user turn is the references first, each scaled to the pixel budget the model was trained on
 *       ({@link #referenceSize}), then their three-line scaffold around the request ({@link #EDIT_SCAFFOLD});</li>
 *   <li>greedy decoding, top_p 0.95, top_k 20, min_p 0, a presence penalty of 1.5 to draw and 0 to edit, at most
 *       {@value #MAX_NEW_TOKENS} new tokens, and thinking off, as their code renders the template.</li>
 * </ul>
 *
 * <p>The model itself runs behind {@link Engine}: in-process it is a llama.cpp vision chat ({@link #LLAMA},
 * fornax-llama's {@code LlamaModel.chatJson}); a test gives a stand-in. A caller loads the model, asks, and frees it before the image
 * model is loaded for the request (the CLI is a process of its own with nothing else loaded; a server holds the
 * upsampler's memory from the pool's budget, beside any set already loaded): {@link #upsample(Map, String, List, Loader)} does all three,
 * for {@code fornax image --upsample}, a Fornax4j Server's {@code upsample} and fornax-api's
 * {@code ImageRequest.withUpsample} alike, with the upsampler's files as {@link #files} finds them on disk, and
 * {@link #drawable} holds its caption to the length an image prompt may be.
 */
public final class PromptUpsampler {

    /**
     * The model, asked as an OpenAI-style chat request in JSON whose {@code {"type": "image", "index": i}} parts stand
     * for {@code images.get(i)}, answering with the engine's response JSON ({@code {"message": {"content": "..."}}}), as
     * {@code LlamaModel.chatJson(requestJson, images, null)} does once the images are its own type.
     */
    @FunctionalInterface
    public interface Engine {
        String chatJson(String requestJson, List<BufferedImage> images);
    }

    /** The system prompts' keys: to draw from a request alone, and to edit with references. */
    public static final String DRAW = "t2i", EDIT = "i2i";

    /** The most new tokens the card lets it write. */
    public static final int MAX_NEW_TOKENS = 3584;

    /** The context Black Forest Labs' code gives it ({@code max_model_len}): ten references at their budget, and the answer. */
    public static final int CONTEXT = 8192;

    /** The most references it was trained to take. */
    public static final int MAX_REFERENCES = 10;

    /** Black Forest Labs' user turn for an edit, after the references: {@code %s} is the request. */
    static final String EDIT_SCAFFOLD = """
            Reference images follow in order (the first image, the second image, ...).
            User request: %s
            Output the caption.""";

    /** A loaded upsampler model, freed when closed. */
    public interface Model extends Engine, AutoCloseable {
        @Override void close();
    }

    /** Loads the upsampler's model and its vision projector. */
    @FunctionalInterface
    public interface Loader {
        Model load(Path gguf, Path mmproj);

        /**
         * {@link #load(Path, Path)}, its worker, where {@code fornax.isolation} asks for one, started with
         * {@code worker}: a runtime's, which gives it the runtime's environment
         * ({@link org.fornax4j.Worker.Options#environmentEdit}, #1273). By default, {@code load(gguf, mmproj)}.
         */
        default Model load(Path gguf, Path mmproj, org.fornax4j.Worker.Options worker) { return load(gguf, mmproj); }

        /**
         * About how much memory the model takes loaded, for a pool to hold while it is: its files' bytes, by default.
         */
        default long bytes(Path gguf, Path mmproj) { return ModelPool.sizeOf(gguf, mmproj); }

        /**
         * This loader, telling {@code held}, the pool's hold of the model's memory ({@link #bytes}), that its memory is
         * taken ({@link ModelPool.Hold#allocated}) once the model has loaded: from then on the machine's free memory
         * shows it, and the hold no longer counts against the pool's floor besides (#1428).
         */
        default Loader allocating(ModelPool.Hold held) {
            Objects.requireNonNull(held, "held");
            Loader self = this;
            return new Loader() {
                @Override public Model load(Path gguf, Path mmproj) { return taken(self.load(gguf, mmproj)); }

                @Override public Model load(Path gguf, Path mmproj, org.fornax4j.Worker.Options worker) {
                    return taken(self.load(gguf, mmproj, worker));
                }

                @Override public long bytes(Path gguf, Path mmproj) { return self.bytes(gguf, mmproj); }

                private Model taken(Model model) {
                    held.allocated();
                    return model;
                }
            };
        }
    }

    /**
     * The upsampler in llama.cpp's vision chat, as {@code fornax see} runs a vision model, with all its layers on the
     * GPU and a context of {@link #CONTEXT}; where {@code fornax.isolation} says models run, as any llama.cpp model is.
     * Its memory is its files' and its KV cache's, read from its header as fornax-llama's provider reads it.
     */
    public static final Loader LLAMA = new Loader() {
        @Override public Model load(Path gguf, Path mmproj) { return load(gguf, mmproj, org.fornax4j.Worker.Options.DEFAULT); }

        @Override public Model load(Path gguf, Path mmproj, org.fornax4j.Worker.Options worker) {
            LlamaModel model = LlamaModel.load(gguf.toString(), mmproj.toString(), LlamaModel.Mode.CHAT, -1, CONTEXT, 1,
                    true, worker);
            return new Model() {
                @Override public String chatJson(String requestJson, List<BufferedImage> images) {
                    return model.chatJson(requestJson, images.stream().map(LlamaModel.Image::of).toList(), null);
                }

                @Override public void close() { model.close(); }
            };
        }

        @Override public long bytes(Path gguf, Path mmproj) {
            return ModelPool.sizeOf(gguf, mmproj) + LlamaProvider.kvCacheBytes(gguf.toString(), CONTEXT);
        }
    };

    /**
     * A caption longer than an image prompt may be ({@link Requests#MAX_IMAGE_PROMPT}): the upsampler's answer, not the
     * request, is at fault, so it is no {@code IllegalArgumentException}.
     */
    public static final class TooLongException extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        private final int length;

        public TooLongException(int length) {
            super("the upsampled prompt is " + length + " characters, more than the " + Requests.MAX_IMAGE_PROMPT
                    + " the image model takes");
            this.length = length;
        }

        /** The caption's length, in characters. */
        public int length() { return length; }
    }

    /** The catalogue's sets that have a prompt upsampler ({@link ModelCatalog#UPSAMPLER}), for messages: flux3-klein. */
    public static String sets() {
        return String.join(", ", ModelCatalog.withGroup(ModelCatalog.UPSAMPLER).stream().map(ModelSet::id).toList());
    }

    /**
     * The prompt upsampler's files for the image set {@code name} names (its alias), by role
     * ({@link ModelCatalog#UPSAMPLER_MODEL}, {@link ModelCatalog#UPSAMPLER_MMPROJ},
     * {@link ModelCatalog#UPSAMPLER_PROMPTS}), from the disk alone: it is never downloaded for a request, as it can be
     * larger than the image model, and is the person's to pull ({@code fornax pull <set> --with pup}).
     *
     * @throws IllegalArgumentException for a name that is no catalogue set with an upsampler: "flux2-klein has no
     *                                  prompt upsampler; flux3-klein has one"
     * @throws UnknownModelException    when its upsampler isn't all on disk: "flux3-klein's prompt upsampler is not
     *                                  downloaded: pull it with fornax pull flux3-klein --with pup" (or "only partly
     *                                  downloaded"), for the caller to say what else to do
     */
    public static Map<String, Path> files(String name, FornaxHub hub) {
        var set = set(name);
        if (set.isEmpty())
            throw new IllegalArgumentException(name + " has no prompt upsampler; " + sets() + " has one");
        ModelStatus s = hub.status(set.get().group(ModelCatalog.UPSAMPLER));
        if (!s.available()) throw new UnknownModelException(set.get().id() + "'s prompt upsampler is "
                + (s.state() == ModelStatus.State.PARTIAL ? "only partly downloaded" : "not downloaded")
                + ": pull it with " + pullCommand(set.get()));
        return s.paths();
    }

    /**
     * The catalogue set {@code name} names (its id or alias, {@link ModelSet#isNamed}) if it has a prompt upsampler:
     * the set whose upsampler {@link #files} finds by that name. A kept fine-tune has none, so its manifests aren't
     * read: a listing asks this of each image model it shows.
     */
    public static Optional<ModelSet> set(String name) {
        return ModelCatalog.withGroup(ModelCatalog.UPSAMPLER).stream().filter(m -> m.isNamed(name)).findFirst();
    }

    /** The command that pulls {@code set}'s prompt upsampler: {@code fornax pull flux3-klein --with pup}. */
    public static String pullCommand(ModelSet set) {
        return ModelCatalog.pullCommand(set.id(), List.of(ModelCatalog.UPSAMPLER));
    }

    /**
     * The caption for {@code request} and its references ({@link #upsample(String, List)}), from the upsampler whose
     * files {@link #files} gave: its system prompts read, its model loaded by {@code loader}, asked, and closed before
     * this returns, whatever it answered, so that the image model loads into the memory it had.
     *
     * @throws IOException              for a system prompts file that can't be read
     * @throws IllegalStateException    for one that isn't the model's ({@link #systemPrompts}), and when the model
     *                                  answers with nothing
     * @throws IllegalArgumentException as {@link #upsample(String, List)} refuses the request
     */
    public static String upsample(Map<String, Path> files, String request, List<BufferedImage> references,
                                  Loader loader) throws IOException {
        Map<String, String> systemPrompts;
        try { systemPrompts = systemPrompts(files.get(ModelCatalog.UPSAMPLER_PROMPTS)); }
        catch (IllegalArgumentException e) { throw new IllegalStateException(e.getMessage(), e); }
        Path gguf = files.get(ModelCatalog.UPSAMPLER_MODEL), mmproj = files.get(ModelCatalog.UPSAMPLER_MMPROJ);
        try (Model model = loader.load(gguf, mmproj)) {
            return new PromptUpsampler(systemPrompts, model).upsample(request, references);
        }
    }

    /** About how much memory the upsampler whose files {@link #files} gave takes, loaded by {@code loader}. */
    public static long bytes(Map<String, Path> files, Loader loader) {
        return loader.bytes(files.get(ModelCatalog.UPSAMPLER_MODEL), files.get(ModelCatalog.UPSAMPLER_MMPROJ));
    }

    /**
     * The caption, if it is no longer than an image prompt may be ({@link Requests#MAX_IMAGE_PROMPT} characters).
     *
     * @throws TooLongException for a longer one
     */
    public static String drawable(String caption) {
        if (caption.length() > Requests.MAX_IMAGE_PROMPT) throw new TooLongException(caption.length());
        return caption;
    }

    private final Map<String, String> systemPrompts;
    private final Engine engine;

    /**
     * @param systemPrompts the model's system prompts by key, as {@link #systemPrompts(Path)} reads them; {@link #DRAW}
     *                      and {@link #EDIT} are needed
     * @param engine        the loaded model
     */
    public PromptUpsampler(Map<String, String> systemPrompts, Engine engine) {
        this.systemPrompts = Map.copyOf(systemPrompts);
        this.engine = Objects.requireNonNull(engine, "engine");
        for (String key : List.of(DRAW, EDIT))
            if (this.systemPrompts.get(key) == null || this.systemPrompts.get(key).isBlank())
                throw new IllegalArgumentException("the upsampler's system prompts have no " + key);
    }

    /**
     * The system prompts in the model's {@code system_prompts.json}: a JSON object of strings by key.
     *
     * @throws IOException for a file that can't be read
     * @throws IllegalArgumentException for one that isn't such an object, or lacks {@link #DRAW} or {@link #EDIT}
     */
    public static Map<String, String> systemPrompts(Path json) throws IOException {
        Object doc;
        try { doc = Json.parse(Files.readString(json, StandardCharsets.UTF_8)); }
        catch (RuntimeException e) { throw new IllegalArgumentException(json + " isn't JSON: " + e.getMessage(), e); }
        if (!(doc instanceof Map<?, ?> map)) throw new IllegalArgumentException(json + " isn't a JSON object of system prompts");
        Map<String, String> out = new LinkedHashMap<>();
        map.forEach((k, v) -> { if (k instanceof String key && v instanceof String text) out.put(key, text); });
        for (String key : List.of(DRAW, EDIT))
            if (out.get(key) == null || out.get(key).isBlank()) throw new IllegalArgumentException(json + " has no " + key + " system prompt");
        return out;
    }

    /**
     * The caption to draw with: {@code request} rewritten by the model, from the request alone or, with references,
     * as an edit of them.
     *
     * @param request    what the person asked for, in any language (the caption is English)
     * @param references the images to edit or compose from, in order; empty to draw from the request alone
     * @throws IllegalArgumentException for a blank request, or more than {@link #MAX_REFERENCES} references
     * @throws IllegalStateException when the model answers with nothing, which is no prompt to draw
     */
    public String upsample(String request, List<BufferedImage> references) {
        if (request == null || request.isBlank()) throw new IllegalArgumentException("nothing to upsample: the request is blank");
        if (references.size() > MAX_REFERENCES)
            throw new IllegalArgumentException("the upsampler takes at most " + MAX_REFERENCES + " reference images, not " + references.size());
        List<BufferedImage> scaled = references.stream().map(r -> scaled(r, references.size())).toList();
        String response = engine.chatJson(request(request.strip(), scaled.size()), scaled);
        Object content = Json.get(Json.parse(response), "message", "content");
        String caption = content instanceof String s ? withoutEmptyThinking(s).strip() : "";
        if (caption.isEmpty()) throw new IllegalStateException("the prompt upsampler gave no prompt");
        return caption;
    }

    /** The chat request for a request and that many references, as {@link #upsample} sends it. */
    String request(String request, int references) {
        boolean edit = references > 0;
        StringBuilder b = new StringBuilder("{\"messages\": [{\"role\": \"system\", \"content\": ")
                .append(Json.quote(systemPrompts.get(edit ? EDIT : DRAW))).append("}, {\"role\": \"user\", \"content\": ");
        if (!edit) b.append(Json.quote(request));
        else {
            b.append('[');
            for (int i = 0; i < references; i++) b.append("{\"type\": \"image\", \"index\": ").append(i).append("}, ");
            b.append("{\"type\": \"text\", \"text\": ").append(Json.quote(EDIT_SCAFFOLD.formatted(request))).append("}]");
        }
        return b.append("}], \"temperature\": 0, \"top_p\": 0.95, \"top_k\": 20, \"min_p\": 0")
                .append(", \"presence_penalty\": ").append(edit ? "0" : "1.5")
                .append(", \"max_tokens\": ").append(MAX_NEW_TOKENS)
                .append(", \"enable_thinking\": false}").toString();
    }

    /** A template that renders thinking off as an empty {@code <think></think>} block may leave it in the content. */
    private static String withoutEmptyThinking(String s) {
        String t = s.stripLeading();
        if (!t.startsWith("<think>")) return s;
        int end = t.indexOf("</think>");
        return end >= 0 && t.substring("<think>".length(), end).isBlank() ? t.substring(end + "</think>".length()) : s;
    }

    /**
     * The size a reference is given to the model, as Black Forest Labs' code gives it: each side rounded to a multiple
     * of 32, within a pixel budget that shrinks as there are more references (about 1 MP for one, 724 x 724 for two,
     * 512 x 512 from three), the aspect kept.
     */
    static int[] referenceSize(int width, int height, int references) {
        final int m = 32;
        long cap = references <= 1 ? 1024L * 1024 : references == 2 ? 724L * 724 : 512L * 512;
        // Math.rint: halves to even, as Python's round() in their code
        int w = Math.max(m, (int) Math.rint(width / (double) m) * m);
        int h = Math.max(m, (int) Math.rint(height / (double) m) * m);
        if ((long) w * h > cap) {
            double beta = Math.sqrt((double) width * height / cap);
            w = floor(width / beta, m);
            h = floor(height / beta, m);
        }
        if ((long) w * h > cap) {
            if (w == m) h = floor((double) cap / w, m);
            else w = floor((double) cap / h, m);
        }
        return new int[] {w, h};
    }

    private static int floor(double v, int m) { return Math.max(m, (int) Math.floor(v / m) * m); }

    /** The reference as the model is given it: over white where it is transparent, at {@link #referenceSize}. */
    private static BufferedImage scaled(BufferedImage ref, int references) {
        int[] size = referenceSize(ref.getWidth(), ref.getHeight(), references);
        BufferedImage out = new BufferedImage(size[0], size[1], BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, size[0], size[1]);
            g.drawImage(ref, 0, 0, size[0], size[1], null);
        } finally {
            g.dispose();
        }
        return out;
    }
}
