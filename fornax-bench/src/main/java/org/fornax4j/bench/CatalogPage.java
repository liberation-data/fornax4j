package org.fornax4j.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

import static org.fornax4j.bench.Benchmarks.JSON;

/**
 * {@link ModelCatalog} as the website's data ({@code website/src/data/catalog.json}), which the Models page and the
 * landing page's "What runs on Fornax4j" are built from, and as the alias lists in the README and the guides
 * ({@link AliasLists}). One source, so a catalogue change is one edit and a regeneration rather than three hand-edited
 * lists.
 *
 * <p>The catalogue knows each file's repo, commit and sha256, not its size or its repo's license, so those come from the
 * Hugging Face Hub, at the commit each file is pinned to, and are kept in the file's {@code hub} section. A pinned
 * commit's facts don't change, so {@code sync} asks the Hub only for what isn't there yet, and {@code check} (and
 * {@code CatalogPageTest}) need no network.
 *
 * <pre>./gradlew syncCatalog                 # writes catalog.json and the alias lists</pre>
 */
public final class CatalogPage {
    private CatalogPage() {}

    static final Path CATALOG = Path.of("website/src/data/catalog.json");
    /** Measured memory per catalogue id (#468): used where there, an estimate from the download where not. */
    static final Path MEASURED = Path.of("website/src/data/catalogue-benchmarks.json");
    /**
     * The catalogue's figures for fornax-core to read at run time ({@code CatalogueFigures}): each set's memory, and
     * each file's size, as catalog.json has them, so that a model can be weighed before it is downloaded (#1408).
     */
    static final Path FIGURES = Path.of("fornax-core/src/main/resources/org/fornax4j/internal/catalogue-figures.tsv");

    /**
     * The traits the landing page's control and the Models page's primary filter offer, in order. A model is in a
     * segment when it declares one of the segment's capabilities, or, while it declares none
     * ({@link ModelSet#capabilities()} empty), when its kind is one of the segment's kinds, so the pages work before
     * the catalogue declares its models' capabilities. A segment with no models isn't shown.
     */
    record Segment(String id, String label, List<Capability> capabilities, List<Kind> kinds) {
        boolean has(ModelSet m) {
            return m.capabilities().isEmpty() ? kinds.contains(m.kind()) : capabilities.stream().anyMatch(m.capabilities()::contains);
        }
    }

    static final List<Segment> SEGMENTS = List.of(
            new Segment("chat", "Chat", List.of(Capability.CHAT), List.of(Kind.CHAT)),
            new Segment("tools", "Tools", List.of(Capability.TOOLS), List.of()),
            new Segment("vision", "Vision", List.of(Capability.VISION, Capability.OCR, Capability.DETECTION, Capability.SEGMENTATION),
                    List.of(Kind.VISION, Kind.DETECTION, Kind.SEGMENTATION)),
            new Segment("image", "Image", List.of(Capability.IMAGE, Capability.IMAGE_EDIT), List.of(Kind.IMAGE)),
            new Segment("video", "Video", List.of(Capability.VIDEO), List.of(Kind.VIDEO)),
            new Segment("audio", "Audio", List.of(Capability.SPEECH, Capability.TRANSCRIPTION, Capability.SONG, Capability.STEMS),
                    List.of(Kind.SPEECH, Kind.TRANSCRIPTION, Kind.SONG, Kind.VAD)),
            new Segment("embeddings", "Embeddings", List.of(Capability.EMBEDDING, Capability.RERANK),
                    List.of(Kind.EMBEDDING, Kind.RERANK)));

    /**
     * The models the landing page shows, in the order it shows them: each segment takes the first six of these it has
     * (src/lib/catalog.ts), so a model featured for one trait may show under another it has too. The six chat models
     * come first, so the chat segment keeps them when the vision-language models that chat join it (#399 part 2);
     * those show under vision.
     */
    static final List<String> FEATURED = List.of(
            "qwen3-4b", "gpt-oss-20b", "qwen3-coder-30b", "qwen3-0.6b", "hy-mt3-7b", "gpt-oss-120b",
            "qwen3.5-9b", "gemma4-26b", "qwen3.8-27b", "qwen3-vl-4b", "glm-ocr", "lightonocr-2-1b", "gemma4-e4b",
            "flux2-klein", "z-image-turbo", "qwen-image", "qwen-image-edit", "ernie-image-turbo",
            "ltx-2.5-distilled", "ltx-2.5-dev",
            "kokoro", "zonos3-mini", "whisper-large-v3-turbo", "qwen3-asr-0.6b", "ace-step", "yue2",
            "all-minilm-l6-v2", "bge-small-en-v1.5", "nomic-embed-text-v1.5", "qwen3-embedding-0.6b", "bge-m3",
            "qwen3-reranker-0.6b");

    /**
     * One line about a model, for its card. A model with none gets its kind and engine ("A chat model, on llama.cpp"),
     * so a new catalogue entry needs no line to appear.
     */
    static final Map<String, String> LINES = Map.ofEntries(
            Map.entry("qwen3-0.6b", "A tiny chat model: quick answers on any machine."),
            Map.entry("qwen3-4b", "A small, capable chat model that calls tools; a good first model."),
            Map.entry("gpt-oss-20b", "OpenAI's open-weight model: reasons, then answers, and calls tools. For 16–24 GB."),
            Map.entry("qwen3-coder-30b", "A coding model that calls tools and answers without reasoning. For 32 GB."),
            Map.entry("hy-mt3-1.8b", "Tencent's translation model, 102 languages, small enough for any laptop."),
            Map.entry("hy-mt3-7b", "Tencent's larger translation model, 102 languages. For 16 GB."),
            Map.entry("granite-4.2-8b", "IBM's Granite 4.2: reasons, then answers, and calls tools. 128K tokens, for 16 GB."),
            Map.entry("gpt-oss-120b", "OpenAI's larger open-weight model, for 128 GB machines."),
            Map.entry("qwen3-vl-4b", "Reads images and answers about them."),
            Map.entry("paddleocr-vl", "Reads a page's text, tables and formulas out of an image."),
            Map.entry("glm-ocr", "Small document OCR: reads a page's text from an image."),
            Map.entry("lightonocr-2-1b", "Small document OCR: a page as markdown, its tables as HTML."),
            Map.entry("medgemma-4b", "Google's medical vision-language model, for images and text."),
            Map.entry("ocria-1", "Transcribes a page to markdown. Not open source: read its license."),
            Map.entry("qwen3.5-4b", "Chat and images in one small model."),
            Map.entry("qwen3.5-9b", "Chat and images, a step up from 4B."),
            Map.entry("gemma4-e4b", "Google's small Gemma 4: chat, images, and it hears audio too."),
            Map.entry("gemma4-e4b-q4", "Google's small Gemma 4 as Q4_0, text only: a smaller download for text work."),
            Map.entry("gemma4-26b", "Google's Gemma 4 mixture of experts: chat and images."),
            Map.entry("qwen3.8-27b", "Chat and images, for 32 GB machines."),
            Map.entry("inkling-2-mini", "Chat and images, for 32 GB machines."),
            Map.entry("qwen4-35b", "Chat and images with a 1M-token context, a mixture of experts. For 64 GB."),
            Map.entry("all-minilm-l6-v2", "Small English embeddings for short passages, trained on up to 128 tokens."),
            Map.entry("bge-small-en-v1.5", "Small English embeddings for search, up to 512 tokens."),
            Map.entry("nomic-embed-text-v1.5",
                    "English embeddings for long texts. Prefix texts with search_query: or search_document:."),
            Map.entry("qwen3-embedding-0.6b", "Text embeddings for search and RAG, in 100+ languages. The default."),
            Map.entry("bge-m3", "Text embeddings in 100+ languages: a text and its translation land close together."),
            Map.entry("qwen3-reranker-0.6b", "Reranks search results: scores how well each passage answers a query."),
            Map.entry("kokoro", "Fast, natural text to speech with built-in voices."),
            Map.entry("zonos3-mini", "Text to speech with 27 voices, British and Irish English among them."),
            Map.entry("voxcpm2", "Text to speech that designs a voice from a description."),
            Map.entry("lfm3-audio", "LiquidAI's audio model speaking, in a female or a male voice. Read its license."),
            Map.entry("whisper-large-v3-turbo", "Speech to text in 99 languages, with a time for every word."),
            Map.entry("whisper-base.en", "Small, fast English speech to text."),
            Map.entry("qwen3-asr-0.6b", "Speech to text in 30 languages, about twice Whisper's speed."),
            Map.entry("qwen3-asr-1.7b", "Speech to text in 30 languages, the larger Qwen3-ASR."),
            Map.entry("lfm3-audio-asr", "LiquidAI's audio model hearing: speech to text. Read its license."),
            Map.entry("flux2-klein", "Black Forest Labs' small FLUX.2: draws, and composes from a reference."),
            Map.entry("flux3-klein", "Black Forest Labs' distilled FLUX 3: draws and edits in 16 steps. Read its license."),
            Map.entry("qwen-image", "Draws from a prompt, and is good at text in images."),
            Map.entry("qwen-image-edit", "Edits the image you give it, as a prompt says."),
            Map.entry("z-image-turbo", "Distilled: an image in 8 steps."),
            Map.entry("ernie-image-turbo", "Baidu's distilled image model: an image in 8 steps."),
            Map.entry("ace-step-turbo", "Songs from a style and your lyrics, fast, without the lyric LM."),
            Map.entry("ace-step", "Songs with vocals: writes its own lyrics, or sings yours."),
            Map.entry("ace-step-xl-turbo", "The larger ACE-Step: songs from a style and your lyrics."),
            Map.entry("ace-step-xl", "The larger ACE-Step, with vocals and its own lyrics."),
            Map.entry("yue2", "Songs with vocals from lyrics. Non-commercial weights."),
            Map.entry("ltx-2.5-distilled", "Lightricks' video model: clips with sound, from a prompt or a first frame."),
            Map.entry("ltx-2.5-dev", "LTX-2.5's undistilled model: slower, and experimental."),
            Map.entry("grounding-dino-tiny", "Finds what a text names in a photo, as boxes."),
            Map.entry("sam2.1-tiny", "Outlines what a box marks in a photo, as a mask."),
            Map.entry("sam2.1-small", "Outlines what a box marks in a photo, a little more closely than tiny."),
            Map.entry("florence-2-base", "Finds and names the things in a photo, captions it, and reads its text."),
            Map.entry("silero-vad", "Finds the speech in a recording, so Whisper hears only that."));

    /**
     * Licenses for repos whose model card doesn't state one, from the original model's card: ggml-org's conversions of
     * GLM-OCR (MIT) and LightOnOCR-2 (Apache-2.0), as the catalogue's notes on them say.
     */
    static final Map<String, String> UNSTATED_LICENSES = Map.of(
            "ggml-org/GLM-OCR-GGUF", "mit",
            "ggml-org/LightOnOCR-2-1B-GGUF", "apache-2.0");

    /**
     * The engine that runs a model, for its card's badge: {@code id} as {@link ModelSet#engine()} spells it, {@code name}
     * for people, and {@code module}, the Fornax module that binds it, whose tile in the landing page's Engines strip
     * the badge links to. llama.cpp is bound twice: fornax-tts has its own copy for speech.
     */
    record Engine(String id, String name, String module) {}

    /** The engine and module that run {@code m}; a new engine fails here until it is added, and its tile to the strip. */
    static Engine engine(ModelSet m) {
        String module = m.module();   // ModelSet's: the one place that names each engine's module
        if (module == null)
            throw new IllegalStateException(m.id() + " runs on " + m.engine() + ", which ModelSet.module doesn't know: add "
                    + "it there, and its module's tile to website/src/lib/engines.ts");
        return new Engine(m.engine(), "onnxruntime".equals(m.engine()) ? "ONNX Runtime" : m.engine(), module);
    }

    /** The memory estimate where none was measured: this many times the download. */
    static final double ESTIMATE_FACTOR = 1.2;

    /** Part roles that hold a model's main weights, whose repo's license is the model's; else its first part's. */
    private static final List<String> MAIN_ROLES = List.of("gguf", "diffusion_model", "dit", "model", "encoder");

    // ---- what the Hub says ----

    /** What the Hub says about one repo at one revision: its license, and its files' sizes. */
    record RepoFacts(String license, Map<String, Long> sizes) {}

    /**
     * The Hub's facts, by {@code repo@revision}: those already in catalog.json, and, for {@code sync}, whatever else
     * {@code fetch} gets. Without a fetcher a missing fact fails, saying to run {@code syncCatalog}.
     */
    static final class Hub {
        private final Map<String, RepoFacts> known = new TreeMap<>();
        private final Function<String, RepoFacts> fetch;

        Hub(Map<String, RepoFacts> known, Function<String, RepoFacts> fetch) {
            this.known.putAll(known);
            this.fetch = fetch;
        }

        RepoFacts facts(Source s) {
            String key = s.repo() + "@" + s.revision();
            RepoFacts f = known.get(key);
            if (f == null || !f.sizes().containsKey(s.file())) {
                if (fetch == null) throw new IllegalStateException(
                        "catalog.json doesn't have " + s.repo() + " " + s.file() + " at " + s.revision() + ": run ./gradlew syncCatalog");
                f = fetch.apply(key);
                if (!f.sizes().containsKey(s.file()))
                    throw new IllegalStateException(s.repo() + " has no " + s.file() + " at " + s.revision());
                known.put(key, f);
            }
            return f;
        }

        long size(Source s) { return facts(s).sizes().get(s.file()); }

        /** The repo's license as its card states it, else {@link #UNSTATED_LICENSES}'s, else null. */
        String license(Source s) {
            String stated = facts(s).license();
            return stated != null ? stated : UNSTATED_LICENSES.get(s.repo());
        }

        /** The facts this catalogue uses, for the file's hub section: only its own files, so a dropped model's go. */
        ObjectNode used(List<ModelSet> sets) {
            Map<String, Map<String, Long>> files = new TreeMap<>();
            for (ModelSet m : sets) for (Part p : m.parts()) {
                Source s = p.primary();
                files.computeIfAbsent(s.repo() + "@" + s.revision(), k -> new TreeMap<>()).put(s.file(), size(s));
            }
            ObjectNode hub = JSON.createObjectNode();
            files.forEach((key, sizes) -> {
                ObjectNode repo = hub.putObject(key);
                repo.put("license", known.get(key).license());
                ObjectNode f = repo.putObject("files");
                sizes.forEach(f::put);
            });
            return hub;
        }
    }

    /** The hub section of an existing catalog.json, or nothing. */
    static Map<String, RepoFacts> knownFacts(JsonNode catalog) {
        Map<String, RepoFacts> facts = new TreeMap<>();
        if (catalog == null) return facts;
        catalog.path("hub").properties().forEach(e -> {
            Map<String, Long> sizes = new TreeMap<>();
            e.getValue().path("files").properties().forEach(f -> sizes.put(f.getKey(), f.getValue().asLong()));
            JsonNode license = e.getValue().path("license");
            facts.put(e.getKey(), new RepoFacts(license.isTextual() ? license.asText() : null, sizes));
        });
        return facts;
    }

    /**
     * The Hub's file list for {@code repo@revision}: {@code /api/models/<repo>/revision/<revision>?blobs=true}, with
     * HF_TOKEN where set (a gated repo's list needs none, but a token does no harm). The license is the model card's:
     * its {@code license}, or for {@code other} its {@code license_name}.
     */
    static RepoFacts fetchFromHub(String key) {
        int at = key.lastIndexOf('@');
        URI uri = URI.create("https://huggingface.co/api/models/" + key.substring(0, at) + "/revision/" + key.substring(at + 1) + "?blobs=true");
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60));
        String token = System.getenv("HF_TOKEN");
        if (token != null && !token.isBlank()) request.header("Authorization", "Bearer " + token);
        try (var http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(20)).build()) {
            HttpResponse<String> r = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalStateException(uri + ": HTTP " + r.statusCode());
            return parseHubListing(JSON.readTree(r.body()));
        } catch (IOException e) {
            throw new IllegalStateException(uri + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(uri + ": interrupted", e);
        }
    }

    /** A repo's facts from the Hub's {@code ?blobs=true} listing. */
    static RepoFacts parseHubListing(JsonNode listing) {
        Map<String, Long> sizes = new TreeMap<>();
        for (JsonNode s : listing.path("siblings")) if (s.has("size")) sizes.put(s.path("rfilename").asText(), s.path("size").asLong());
        JsonNode card = listing.path("cardData");
        String license = card.path("license").isTextual() ? card.path("license").asText() : null;
        if ("other".equals(license) && card.path("license_name").isTextual()) license = card.path("license_name").asText();
        return new RepoFacts(license, sizes);
    }

    // ---- the page's data ----

    /** The capability's name as the server's {@code GET /v1/models} spells it: lower case. */
    static String wire(Capability c) { return c.name().toLowerCase(Locale.ROOT); }

    static String wire(Kind k) { return k.name().toLowerCase(Locale.ROOT); }

    /**
     * catalog.json for {@code sets}: the segments, the featured ids, each model, and the Hub facts it used.
     * {@code measured} is catalogue-benchmarks.json, or null.
     */
    static ObjectNode build(List<ModelSet> sets, Hub hub, JsonNode measured) {
        ObjectNode root = JSON.createObjectNode();
        root.put("schemaVersion", 2);
        root.put("about", "Fornax4j's model catalogue (ModelCatalog), for the Models page and the landing page. Generated by"
                + " ./gradlew syncCatalog: don't edit. Sizes are bytes. A model's segments are the traits it is listed under:"
                + " its capabilities, or while it declares none, its kind. Its engine is the native engine that runs it and the"
                + " Fornax module that binds it. chatDefaults, where a model has them, are what a chat with it is asked with when the"
                + " request sets none, for free text only.");
        ArrayNode segments = root.putArray("segments");
        for (Segment s : SEGMENTS) {
            ObjectNode n = segments.addObject();
            n.put("id", s.id());
            n.put("label", s.label());
            n.put("count", sets.stream().filter(s::has).count());
        }
        ArrayNode featured = root.putArray("featured");
        FEATURED.stream().filter(id -> sets.stream().anyMatch(m -> m.id().equals(id))).forEach(featured::add);
        ArrayNode models = root.putArray("models");
        for (ModelSet m : sets) models.add(model(m, hub, measured));
        root.set("hub", hub.used(sets));
        return root;
    }

    private static ObjectNode model(ModelSet m, Hub hub, JsonNode measured) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", m.id());
        m.aliases().forEach(n.putArray("aliases")::add);
        n.put("title", m.title());
        n.put("kind", wire(m.kind()));
        Engine engine = engine(m);
        ObjectNode e = n.putObject("engine");
        e.put("id", engine.id());
        e.put("name", engine.name());
        e.put("module", engine.module());
        n.put("line", line(m));
        ArrayNode caps = n.putArray("capabilities");
        m.capabilities().forEach(c -> caps.add(wire(c)));
        ArrayNode segs = n.putArray("segments");
        SEGMENTS.stream().filter(s -> s.has(m)).forEach(s -> segs.add(s.id()));
        n.put("featured", FEATURED.contains(m.id()));
        n.put("gated", m.gated());
        // a model's own sampling where a chat sets none, for free text (ModelSet.ChatDefaults): only where it has some
        if (m.chatDefaults().frequencyPenalty() != null)
            n.putObject("chatDefaults").put("frequencyPenalty", m.chatDefaults().frequencyPenalty());
        Source main = mainPart(m).primary();
        ObjectNode license = n.putObject("license");
        license.put("name", hub.license(main));
        license.put("note", m.license());
        ObjectNode hf = n.putObject("hf");
        hf.put("repo", main.repo());
        hf.put("revision", main.revision());
        ArrayNode files = n.putArray("files");
        long total = 0;
        for (Part p : m.parts()) {
            Source s = p.primary();
            long size = hub.size(s);
            total += size;
            ObjectNode f = files.addObject();
            f.put("role", p.role());
            f.put("repo", s.repo());
            f.put("file", s.file());
            f.put("revision", s.revision());
            f.put("bytes", size);
        }
        n.put("downloadBytes", total);
        n.set("memory", memory(m.id(), total, measured));
        return n;
    }

    static String line(ModelSet m) {
        String line = LINES.get(m.id());
        if (line != null) return line;
        String a = m.kind().aNoun();
        return Character.toUpperCase(a.charAt(0)) + a.substring(1) + ", on " + engine(m).name() + ".";
    }

    static Part mainPart(ModelSet m) {
        return MAIN_ROLES.stream().map(m::part).flatMap(Optional::stream).findFirst().orElse(m.parts().getFirst());
    }

    /**
     * What it takes to run: the largest peak measured (resident set plus GPU memory, which on unified memory come out
     * of the same RAM) where catalogue-benchmarks.json has the model, else {@link #ESTIMATE_FACTOR} times the download,
     * labelled as an estimate.
     */
    static ObjectNode memory(String id, long downloadBytes, JsonNode measured) {
        ObjectNode n = JSON.createObjectNode();
        JsonNode results = measured == null ? null : measured.path("models").path(id).path("results");
        double best = 0;
        String where = null;
        if (results != null) for (var profile : results.properties()) for (var backend : profile.getValue().properties()) {
            JsonNode r = backend.getValue();
            double gib = r.path("peakRssGiB").asDouble() + (r.path("peakGpuGiB").isNumber() ? r.path("peakGpuGiB").asDouble() : 0);
            if (gib > best) {
                best = gib;
                where = measured.path("profiles").path(profile.getKey()).path("name").asText(profile.getKey()) + ", "
                        + backend.getKey().toUpperCase(Locale.ROOT).replace("VULKAN", "Vulkan").replace("METAL", "Metal");
            }
        }
        if (where != null) {
            n.put("bytes", Math.round(best * (1L << 30)));
            n.put("basis", "measured");
            n.put("note", "peak measured, " + where);
        } else {
            n.put("bytes", Math.round(downloadBytes * ESTIMATE_FACTOR));
            n.put("basis", "estimate");
            n.put("note", "estimate: " + ESTIMATE_FACTOR + " × the download");
        }
        return n;
    }

    // ---- the files ----

    /** catalog.json as written: Jackson's indented form, with LF line ends on every system, and a final newline. */
    static String text(JsonNode catalog) throws IOException {
        return JSON.writer(new DefaultPrettyPrinter().withObjectIndenter(new DefaultIndenter("  ", "\n"))).writeValueAsString(catalog) + "\n";
    }

    /**
     * The figures fornax-core reads at run time ({@link #FIGURES}), from catalog.json as built: a {@code memory} line
     * for each set (its id, bytes and basis) and a {@code file} line for each of its files (repo, commit, path and
     * bytes), tab-separated, each file once.
     */
    static String figures(JsonNode catalog) {
        StringBuilder out = new StringBuilder("""
                # Generated by ./gradlew syncCatalog from catalog.json: don't edit. What fornax-core weighs a catalogue
                # model by before it is downloaded (CatalogueFigures), tab-separated:
                # memory <id> <bytes> <measured|estimate>
                # file <repo> <commit> <path> <bytes>
                """);
        Set<String> files = new LinkedHashSet<>();
        for (JsonNode m : catalog.path("models")) {
            JsonNode memory = m.path("memory");
            out.append(String.join("\t", "memory", m.path("id").asText(), memory.path("bytes").asText(),
                    memory.path("basis").asText())).append('\n');
            for (JsonNode f : m.path("files"))
                files.add(String.join("\t", "file", f.path("repo").asText(), f.path("revision").asText(),
                        f.path("file").asText(), f.path("bytes").asText()));
        }
        files.forEach(f -> out.append(f).append('\n'));
        return out.toString();
    }

    /** The files {@code sync} writes, by path from the repository's root, with what they should say. */
    static Map<Path, String> expected(Path root, Hub hub) throws IOException {
        Path measuredFile = root.resolve(MEASURED);
        JsonNode measured = Files.isRegularFile(measuredFile) ? JSON.readTree(measuredFile.toFile()) : null;
        ObjectNode catalog = build(ModelCatalog.all(), hub, measured);
        Map<Path, String> out = new LinkedHashMap<>();
        out.put(CATALOG, text(catalog));
        out.put(FIGURES, figures(catalog));
        for (Path doc : List.of(AliasLists.README, AliasLists.MODELS_GUIDE, AliasLists.REFERENCE))
            out.put(doc, AliasLists.render(Files.readString(root.resolve(doc)), AliasLists.DOCS.get(doc), ModelCatalog.all(), catalog));
        return out;
    }

    /** The files that differ from what they should say: empty when everything is current. */
    static List<Path> stale(Path root) throws IOException {
        Map<Path, String> expected = expected(root, new Hub(knownFacts(read(root)), null));
        List<Path> stale = new ArrayList<>();
        for (var e : expected.entrySet()) {
            Path p = root.resolve(e.getKey());
            // a checkout with CRLF line ends (Windows, autocrlf) is current if its text is
            if (!Files.isRegularFile(p) || !lf(Files.readString(p)).equals(lf(e.getValue()))) stale.add(e.getKey());
        }
        return stale;
    }

    private static String lf(String text) { return text.replace("\r\n", "\n"); }

    private static JsonNode read(Path root) throws IOException {
        Path p = root.resolve(CATALOG);
        return Files.isRegularFile(p) ? JSON.readTree(p.toFile()) : null;
    }

    /** {@code sync} (the default) writes the files; {@code check} fails when one is stale. Run from the repository's root. */
    public static void main(String[] args) throws IOException {
        Path root = Path.of("").toAbsolutePath();
        if (args.length > 0 && args[0].equals("check")) {
            List<Path> stale = stale(root);
            if (!stale.isEmpty()) {
                System.err.println("Stale, from ModelCatalog: " + stale + ". Run ./gradlew syncCatalog");
                System.exit(1);
            }
            return;
        }
        Set<Path> written = new LinkedHashSet<>();
        for (var e : expected(root, new Hub(knownFacts(read(root)), CatalogPage::fetchFromHub)).entrySet()) {
            Path p = root.resolve(e.getKey());
            if (Files.isRegularFile(p) && lf(Files.readString(p)).equals(lf(e.getValue()))) continue;
            Files.createDirectories(p.getParent());
            Files.writeString(p, e.getValue());
            written.add(e.getKey());
        }
        System.out.println(written.isEmpty() ? "Up to date" : "Wrote " + written);
    }
}
