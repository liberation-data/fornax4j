package org.liberationdata.fornax.onnx.vision;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;
import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.onnx.OnnxModel;
import org.liberationdata.fornax.onnx.WordPiece;

/**
 * The vision models Fornax knows by name, as {@code LlamaModel.Weights} are for llama.cpp's: each is a
 * {@link ModelCatalog} set, whose files are pinned there by commit and sha256, so what {@code fornax pull} fetches is what
 * these open. A file missing from the Hugging Face cache fails with the {@code fornax pull} command that fetches it;
 * {@link #downloaded()} says whether they are all there first.
 *
 * <p>An app names the model by {@link #title()}, from what it loaded, not a name of its own.
 */
public enum VisionWeights {
    /** Grounding DINO tiny (IDEA-Research), as onnx-community converted it: detection of what a text names. Apache-2.0. */
    GROUNDING_DINO_TINY("grounding-dino-tiny"),
    /** SAM 2.1 tiny (Meta), as onnx-community converted it: segmentation of what a box holds ({@link Sam2}). Apache-2.0. */
    SAM2_1_TINY("sam2.1-tiny"),
    /** SAM 2.1 small: {@link #SAM2_1_TINY}'s larger sibling. Apache-2.0. */
    SAM2_1_SMALL("sam2.1-small"),
    /**
     * Florence-2 base (Microsoft), as onnx-community converted it: detection without labels, captions and reading text,
     * a task prompt each ({@link Florence2}). MIT.
     */
    FLORENCE_2_BASE("florence-2-base");

    private final String id;

    VisionWeights(String id) {
        this.id = id;
    }

    /** Its catalogue entry. */
    public ModelSet set() {
        return ModelCatalog.require(id);
    }

    /** The catalogue's id: {@code "grounding-dino-tiny"}. */
    public String id() {
        return id;
    }

    /** Its name for people: {@code "Grounding DINO tiny"}. */
    public String title() {
        return set().title();
    }

    /**
     * What kind of model it is, in words, as everywhere Fornax names a kind ({@link ModelSet.Kind#noun()}): "object
     * detector", "segmentation model". With {@link #title()}, how an app names the model it loaded: "Grounding DINO tiny,
     * object detector".
     */
    public String kind() {
        return set().kind().noun();
    }

    /** Its license, as the catalogue gives it. */
    public String license() {
        return set().license();
    }

    /** Whether every file of the set is in the Hugging Face cache, as {@link HfCache#find} finds the pinned file. */
    public boolean downloaded() {
        return set().parts().stream().map(ModelSet.Part::primary).allMatch(s -> HfCache.find(s.repo(), s.file()).isPresent());
    }

    /** The command that fetches the set's files: {@code fornax pull <id>}. */
    public String downloadCommand() {
        var files = set().parts().stream().map(p -> p.primary().file()).toArray(String[]::new);
        return HfCache.fetchCommand(set().parts().getFirst().primary().repo(), files);
    }

    /** The file of part {@code role}, pinned. */
    OnnxModel.Pinned pinned(String role) {
        return pinned(set(), role, this::file);
    }

    /** The model file of part {@code role} and its data file, if the set has one ({@code "<role> data"}). */
    OnnxModel.Source source(String role) {
        return source(set(), role, this::file);
    }

    /** The tokenizer of a detection model, checked against its pin first. */
    WordPiece tokenizer() {
        return tokenizer(set(), this::file);
    }

    /** The file of part {@code role} in the Hugging Face cache, where {@code fornax pull} puts it. */
    private Path file(String role) {
        var src = part(set(), role);
        return HfCache.require(src.repo(), src.file());
    }

    /**
     * The file of a set's part {@code role}, found by {@code files} (by role) and pinned to the catalogue's sha256: by
     * role rather than from the cache, so that a set found elsewhere (a runtime's own hub) is opened from where it was
     * found.
     */
    static OnnxModel.Pinned pinned(ModelSet set, String role, Function<String, Path> files) {
        String sha256 = part(set, role).sha256();   // a role the set hasn't refused before any file is looked for
        return new OnnxModel.Pinned(files.apply(role), sha256);
    }

    /** {@link #source(String)} for a set's files found by role, as {@link #pinned(ModelSet, String, Function)} has them. */
    static OnnxModel.Source source(ModelSet set, String role, Function<String, Path> files) {
        boolean data = set.part(role + " data").isPresent();
        return new OnnxModel.Source(pinned(set, role, files), data ? List.of(pinned(set, role + " data", files)) : List.of());
    }

    /** {@link #tokenizer()} for a set's files found by role. */
    static WordPiece tokenizer(ModelSet set, Function<String, Path> files) {
        return WordPiece.fromTokenizerJson(text(set, "tokenizer", files));
    }

    /** The text of part {@code role}, a tokenizer or a config, checked against its pin first. */
    String text(String role) {
        return text(set(), role, this::file);
    }

    /** {@link #text(String)} for a set's files found by role. */
    static String text(ModelSet set, String role, Function<String, Path> files) {
        return new String(OnnxModel.read(pinned(set, role, files)), StandardCharsets.UTF_8);
    }

    private static ModelSet.Source part(ModelSet set, String role) {
        return set.part(role).orElseThrow(() -> new IllegalArgumentException(set.id() + " has no " + role)).primary();
    }

    /** By id or name, ignoring case and '-' or '.' vs '_': "grounding-dino-tiny", "sam2.1-small". */
    public static VisionWeights named(String name) {
        for (var w : values()) if (w.id.equalsIgnoreCase(name) || w.name().equalsIgnoreCase(name.replace('-', '_').replace('.', '_'))) return w;
        throw new IllegalArgumentException("No vision model named " + name);
    }
}
