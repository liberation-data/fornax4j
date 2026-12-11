package org.liberationdata.fornax.hub;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * What a repo's model card says of its model, in the YAML front matter of its {@code README.md}: its
 * {@code pipeline_tag}, its {@code tags} and its {@code base_model} (#758). A file's header can't say everything: a
 * replacement text encoder for an image model is published as an ordinary language model's GGUF, and only its card
 * says it is for drawing ({@code pipeline_tag: text-to-image}) and that it is a text encoder (the tag
 * {@code text-encoder}). {@link FornaxHub} pulls the card beside a model it pulls by reference, into the same snapshot
 * ({@link #of}); nothing here asks the Hub.
 *
 * <p>Only those three keys are read, by a small parser of the front matter's top level that takes a key's value as a
 * plain or quoted string, a flow list ({@code [a, b]}) or a block list ({@code - a} on the lines after it): no YAML
 * library, as Fornax4j has none, and nothing else in the card is looked at. A card that isn't there, is larger than
 * {@link #MAX_BYTES}, has no front matter or doesn't close it says nothing: a missing fact, never a failure.
 *
 * @param pipelineTag what the card says the model does ({@code text-to-image}, {@code text-generation}, ...), lower
 *                    case; null where it doesn't say
 * @param tags        its tags, lower case, in its order
 * @param baseModels  the models it was made from ({@code base_model}: one or a list), as written
 */
public record ModelCard(String pipelineTag, List<String> tags, List<String> baseModels) {
    public ModelCard {
        pipelineTag = pipelineTag == null || pipelineTag.isBlank() ? null : pipelineTag.strip().toLowerCase(Locale.ROOT);
        tags = tags.stream().map(t -> t.strip().toLowerCase(Locale.ROOT)).filter(t -> !t.isEmpty()).toList();
        baseModels = baseModels.stream().map(String::strip).filter(b -> !b.isEmpty()).toList();
    }

    /** The card's file in a repo: what the Hub shows as its model card. */
    public static final String FILE = "README.md";

    /**
     * The most of a card read: 1 MiB. A card's front matter is a few hundred bytes and its prose tens of KB; a larger
     * file isn't read at all, nor pulled ({@link FornaxHub}), as a few facts aren't worth more.
     */
    public static final long MAX_BYTES = 1 << 20;

    /** The pipelines that make an image from a prompt: a model whose card names one is for an image model. */
    static final Set<String> IMAGE_PIPELINES = Set.of("text-to-image", "image-to-image");

    /** The tag a card gives a text encoder: what it is, beside what it is for ({@link #pipelineTag}). */
    static final String TEXT_ENCODER_TAG = "text-encoder";

    /**
     * Whether the card says its model is a text encoder for an image model: an image pipeline
     * ({@code text-to-image} or {@code image-to-image}) and the tag {@code text-encoder}, both, as a language model
     * tagged a text encoder with a text pipeline, or an image model's card, is neither.
     */
    public boolean textEncoder() { return pipelineTag != null && IMAGE_PIPELINES.contains(pipelineTag) && tags.contains(TEXT_ENCODER_TAG); }

    /**
     * The card of the Hugging Face snapshot a file is in: its {@code README.md} at the snapshot's root, as
     * {@link FornaxHub} pulls it beside a model pulled by reference. Empty for a file in no snapshot (a folder of one's
     * own), and as {@link #read} is.
     */
    public static Optional<ModelCard> of(Path file) {
        if (file == null) return Optional.empty();
        Path root = ModelKinds.snapshotRoot(file);
        return root == null ? Optional.empty() : read(root.resolve(FILE));
    }

    /** A card file's front matter ({@link #parse}); empty when it isn't there, can't be read or is over {@link #MAX_BYTES}. */
    public static Optional<ModelCard> read(Path card) {
        try {
            if (!Files.isRegularFile(card) || Files.size(card) > MAX_BYTES) return Optional.empty();
            return parse(new String(Files.readAllBytes(card), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * The front matter of a card's text: the lines between a first line of {@code ---} and the next {@code ---} (or
     * {@code ...}), after a byte-order mark and any blank lines (as the Hub's own reader takes it), with any line ends. Empty for a text without it, one that never closes it,
     * or one over {@link #MAX_BYTES} characters; a key it doesn't have is null or an empty list.
     */
    public static Optional<ModelCard> parse(String text) {
        if (text == null || text.length() > MAX_BYTES) return Optional.empty();
        if (text.startsWith("﻿")) text = text.substring(1);
        List<String> lines = text.lines().toList();
        int start = 0;
        while (start < lines.size() && lines.get(start).isBlank()) start++;
        if (start == lines.size() || !lines.get(start).strip().equals("---")) return Optional.empty();
        int end = -1;
        for (int i = start + 1; i < lines.size() && end < 0; i++) {
            String l = lines.get(i).stripTrailing();
            if (l.equals("---") || l.equals("...")) end = i;
        }
        if (end < 0) return Optional.empty();
        List<String> front = lines.subList(start + 1, end);
        List<String> pipeline = values(front, "pipeline_tag");
        return Optional.of(new ModelCard(pipeline.isEmpty() ? null : pipeline.get(0), values(front, "tags"),
                values(front, "base_model")));
    }

    /**
     * A top-level key's value as strings: a scalar's one, a flow list's items, or a block list's from the lines
     * indented (or starting {@code -}) below it; empty for a key that isn't there, or has a mapping (a
     * {@code base_model} given per relation) rather than a list. The first time the key appears.
     */
    private static List<String> values(List<String> front, String key) {
        for (int i = 0; i < front.size(); i++) {
            String line = front.get(i);
            if (!line.startsWith(key) || !line.substring(key.length()).stripLeading().startsWith(":")) continue;
            String rest = uncomment(line.substring(line.indexOf(':', key.length()) + 1)).strip();
            if (rest.startsWith("[")) {
                if (!rest.endsWith("]")) return List.of();   // a flow list over several lines: not read
                List<String> out = new ArrayList<>();
                for (String item : rest.substring(1, rest.length() - 1).split(","))
                    if (!unquote(item.strip()).isEmpty()) out.add(unquote(item.strip()));
                return out;
            }
            if (!rest.isEmpty()) return rest.startsWith("{") || rest.startsWith("|") || rest.startsWith(">")
                    ? List.of() : List.of(unquote(rest));
            List<String> out = new ArrayList<>();
            for (int j = i + 1; j < front.size(); j++) {
                String item = front.get(j);
                if (item.isBlank() || item.stripLeading().startsWith("#")) continue;
                if (!item.startsWith(" ") && !item.startsWith("\t") && !item.startsWith("-")) break;   // the next key
                String s = item.strip();
                if (!s.startsWith("-")) return List.of();   // a mapping under the key, not a list
                String v = unquote(uncomment(s.substring(1)).strip());
                if (!v.isEmpty()) out.add(v);
            }
            return out;
        }
        return List.of();
    }

    /** A value without a comment after it ({@code  # ...}), where a {@code #} after a space starts one. */
    private static String uncomment(String s) {
        int hash = s.indexOf(" #");
        return hash < 0 ? s : s.substring(0, hash);
    }

    /** A value without the quotes around it, single or double. */
    private static String unquote(String s) {
        if (s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'")))
            return s.substring(1, s.length() - 1).strip();
        return s;
    }
}
