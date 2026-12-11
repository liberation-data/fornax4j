package org.liberationdata.fornax.cli;

import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.hub.GgufFiles;
import org.liberationdata.fornax.hub.GgufHeader;
import org.liberationdata.fornax.hub.ModelKinds;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.hub.ModelStatus;
import org.liberationdata.fornax.hub.ModelStatus.State;
import org.liberationdata.fornax.hub.TextEncoders;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** {@code fornax list}: the catalogue's models and what of each is on disk, then the other GGUF models in the cache. */
final class Listing {
    static final String USAGE = """
            usage: fornax list

            Shows the catalogue's models (the aliases fornax pull takes), whether each is downloaded, partly
            downloaded or not yet, with sizes on disk; then any other GGUF models in the Hugging Face cache, each
            with what its header says it is: a language model fornax chat runs by its org/name:file, an
            embedding model or reranker the server runs, or an image, video or speech model's file that only its
            catalogue set runs. One whose header doesn't say is listed as unknown, not as chat. A language model
            whose model card says it is a text encoder for image models is listed as one, with the image models
            it fits (fornax image <set> "..." --text-encoder <org/name:file>).""";

    /**
     * A GGUF model in the cache that no catalogue alias names, and what its header says it is ({@link #what}): read
     * from the file each time it is listed, so a file pulled before says what it is now (#707).
     */
    record LlmEntry(String repo, String file, long size, int parts, String what) {
        String spec() { return repo + ":" + file; }
        /** Whether fornax chat runs it: a language model's GGUF. */
        boolean chat() { return what.equals(CHAT); }
    }

    /** What {@link #what} says of a language model fornax chat runs. */
    static final String CHAT = "chat";

    /**
     * What a GGUF in the cache is, by its header and a speech projector beside it ({@link ModelKinds#beside}), as
     * {@link LocalModels} decides it: {@value #CHAT} for a language model fornax chat runs; the server's endpoint for
     * an embedding model, a reranker or a stems.cpp model; an image, video, speech or speech-recognition model's file,
     * which only its catalogue set runs; an encoder that other models use, or an embedding model's that pools nothing;
     * a text encoder for image models, by the model card pulled beside it ({@link TextEncoders#imageSets}), naming the
     * sets it fits, though its header is a chat model's (#758); else unknown, saying why, never chat.
     */
    static String what(String ref, Path gguf) {
        Map<String, Object> h = ModelKinds.beside(GgufHeader.read(gguf), gguf);
        if (h.isEmpty()) return "unknown: no GGUF header to read";
        var forImages = TextEncoders.imageSets(gguf, h);
        if (forImages.isPresent()) return forImages.get().isEmpty() ? "a text encoder (no matching image model here)"
                : "a text encoder for " + String.join(", ", forImages.get().stream().map(ModelSet::id).toList())
                  + " (fornax image <set> \"...\" --text-encoder <it>)";
        String arch = GgufHeader.architecture(h).orElse("no architecture");
        if (GgufHeader.encoderOnly(h).isPresent()) return "an encoder that other models use (" + arch + ")";
        if (GgufHeader.unpooled(h).isPresent()) return LocalModels.unpooled(arch);
        var use = ModelKinds.use(h);
        if (use.isEmpty()) return "unknown: its header doesn't say (" + arch + ", no tokenizer)";
        return switch (LocalModels.use(ref, h)) {
            case CHAT -> CHAT;
            case EMBEDDING -> "embeddings: fornax server -m, then POST /v1/embeddings";
            case RERANK -> "reranking: fornax server -m, then POST /v1/rerank";
            case STEMS -> "stem separation: fornax server -m, then POST /v1/audio/stems";
            case IMAGE, VIDEO -> "an image or video model's weights (" + arch + "): only its catalogue set runs it";
            case SPEECH -> "a text-to-speech model (" + arch + "): only its catalogue set runs it";
            case TRANSCRIPTION -> "a speech-recognition model (" + arch + "): only its catalogue set runs it";
            default -> "unknown (" + arch + ")";
        };
    }

    /** Cached GGUF models outside the catalogue, skipping repos whose GGUFs belong to an image, song or speech engine. */
    static List<LlmEntry> otherLlms(Path cacheRoot) {
        List<LlmEntry> out = new ArrayList<>();
        for (String repo : HfCache.repos(cacheRoot)) {
            if (isEngineRepo(repo)) continue;
            Map<String, Path> files = HfCache.files(cacheRoot, repo);
            for (var e : GgufFiles.models(files.keySet()).entrySet()) {
                if (!files.keySet().containsAll(GgufFiles.allParts(e.getValue()))) continue;   // an incomplete split model
                if (inCatalogue(repo, e.getKey())) continue;
                long size = e.getValue().stream().mapToLong(p -> size(files.get(p))).sum();
                out.add(new LlmEntry(repo, e.getKey(), size, e.getValue().size(),
                        what(repo + ":" + e.getKey(), files.get(e.getValue().get(0)))));
            }
        }
        return out;
    }

    private static boolean inCatalogue(String repo, String file) {
        return ModelCatalog.all().stream().anyMatch(m -> m.parts().stream().anyMatch(p -> p.uses(repo, file)));
    }

    /** Repos whose files feed engines other than chat: their GGUFs (ACE-Step's LM, YuE2) aren't chat models. */
    static boolean isEngineRepo(String repo) {
        return ModelCatalog.all().stream().filter(m -> m.kind() != Kind.CHAT && m.kind() != Kind.VISION)
                .flatMap(m -> m.parts().stream()).flatMap(p -> p.sources().stream()).anyMatch(s -> s.repo().equals(repo));
    }

    static int run(FornaxHub hub, PrintStream out) {
        out.println("Cache: " + hub.cacheRoot() + (hub.modelFolders().dirs().isEmpty() ? "" : ", then " + hub.modelFolders().dirs()));
        List<String> missing = new ArrayList<>();
        for (Kind kind : Kind.values()) {
            List<ModelSet> sets = ModelCatalog.of(kind);
            List<String> lines = new ArrayList<>();
            int w = sets.stream().mapToInt(m -> m.id().length()).max().orElse(0);
            for (ModelSet m : sets) {
                ModelStatus s = hub.status(m);
                if (s.state() == State.MISSING) { missing.add(m.id()); continue; }
                String state = s.state() == State.PRESENT ? "" : "  partly downloaded (fornax pull " + m.id() + " finishes it)";
                lines.add(String.format("  %-" + w + "s  %9s  %s%s", m.id(), Fmt.bytes(s.bytesOnDisk()), m.title(), state));
            }
            if (lines.isEmpty()) continue;
            out.println();
            out.println(heading(kind) + ":");
            lines.forEach(out::println);
        }
        List<LlmEntry> others = otherLlms(hub.cacheRoot());
        if (!others.isEmpty()) {
            out.println();
            out.println("Other GGUF models in the cache (fornax chat <org/name:file> runs a chat one):");
            int w = others.stream().mapToInt(e -> e.spec().length()).max().orElse(0);
            for (LlmEntry e : others)
                out.printf("  %-" + w + "s  %9s  %s%s%n", Fmt.name(e.spec()), Fmt.bytes(e.size()), e.what(),
                        e.parts() > 1 ? "  (" + e.parts() + " parts)" : "");
        }
        if (!missing.isEmpty()) {
            out.println();
            out.println("Not downloaded (fornax pull <alias>): " + String.join(", ", missing));
        }
        return 0;
    }

    private static String heading(Kind kind) {
        return switch (kind) {
            case CHAT -> "Chat (fornax chat <alias>)";
            case VISION -> "Vision (fornax see <alias> <image>)";
            case EMBEDDING -> "Embeddings (fornax server -m <alias>, then POST /v1/embeddings)";
            case RERANK -> "Reranking (fornax server -m <alias>, then POST /v1/rerank)";
            case SPEECH -> "Speech (fornax speak --model <alias>)";
            case TRANSCRIPTION -> "Speech to text (fornax transcribe --model <alias>)";
            case IMAGE -> "Image (fornax image <alias>)";
            case SONG -> "Song (fornax song <alias>)";
            case DETECTION -> "Detection (fornax server -m <alias>, then POST /v1/detections)";
            case VAD -> "Voice activity detection (fornax transcribe --vad)";
            default -> kind.name().charAt(0) + kind.name().substring(1).toLowerCase(Locale.ROOT) + " (from Java)";
        };
    }

    private static long size(Path p) {
        try { return Files.size(p); } catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
