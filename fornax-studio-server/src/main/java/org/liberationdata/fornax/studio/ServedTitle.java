package org.liberationdata.fornax.studio;

import org.liberationdata.fornax.hub.GgufFiles;
import org.liberationdata.fornax.hub.ModelRef;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A readable title for a model a Fornax4j Server serves outside the catalogue, from its served id alone, as its
 * {@code GET /v1/models} gives no title (fornax-studio#107): the GGUF file's stem where the id names a file
 * ({@code ggml-org/bge-m3-Q8_0-GGUF@9eba04c:bge-m3-q8_0.gguf} is {@code bge-m3-q8_0}), else the repo's name without
 * its owner and a {@code -GGUF} suffix ({@code ggml-org/bge-m3-Q8_0-GGUF:Q8_0} is {@code bge-m3-Q8_0}). A revision is
 * left out; a Hugging Face URL, or {@code hf.co/}, reads as the reference it names; a plain name is itself.
 */
final class ServedTitle {
    private ServedTitle() {}

    private static final Pattern GGUF_SUFFIX = Pattern.compile("[-_.]gguf$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SPLIT_PART = Pattern.compile("-\\d{5}-of-\\d{5}$", Pattern.CASE_INSENSITIVE);
    private static final Pattern MODEL_FILE = Pattern.compile("\\.(gguf|bin|safetensors|onnx)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern HOST = Pattern.compile("^(?:https?://)?(?:www\\.)?(?:huggingface\\.co|hf\\.co)/",
            Pattern.CASE_INSENSITIVE);

    /** The title for the served id {@code served}; the id itself where nothing readable can be made of it. */
    static String of(String served) {
        if (served == null || served.isBlank()) return served;
        String id = reference(served.strip());
        String title = ModelRef.tryParse(id).map(ServedTitle::of).orElseGet(() -> plain(id));
        return title.isBlank() ? served : title;
    }

    private static String of(ModelRef ref) {
        if (ref.tag() != null && MODEL_FILE.matcher(ref.tag()).find()) return stem(ref.tag());
        String repo = ref.repo().substring(ref.repo().indexOf('/') + 1);
        return GGUF_SUFFIX.matcher(repo).replaceFirst("");
    }

    /** A Hugging Face URL, or a reference with its host ({@code hf.co/owner/repo:Q8_0}), as the plain reference. */
    private static String reference(String id) {
        if (!HOST.matcher(id).find()) return id;
        String url = id.regionMatches(true, 0, "http", 0, 4) ? id : "https://" + id;
        Optional<String> hint = ModelRef.urlHint(url);
        return hint.orElseGet(() -> HOST.matcher(id).replaceFirst(""));
    }

    /** A name that isn't a reference: its last path segment, a model file by its stem, without a revision. */
    private static String plain(String id) {
        int at = id.indexOf('@');
        String name = GgufFiles.name(at > 0 ? id.substring(0, at) : id);
        return MODEL_FILE.matcher(name).find() ? stem(name) : name;
    }

    /** A model file's name without its folder, extension and split part ({@code -00001-of-00003}). */
    private static String stem(String file) {
        return SPLIT_PART.matcher(MODEL_FILE.matcher(GgufFiles.name(file)).replaceFirst("")).replaceFirst("");
    }
}
