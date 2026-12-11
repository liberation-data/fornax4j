package org.liberationdata.fornax.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * What to ask a {@link Decider}: an instruction, the input it is about, and the labels to choose among, with a system
 * prompt and images if given. The model reads them as a chat: a system message of the system prompt (if any), the
 * instruction and a line naming the labels, then the input as the user's message, with its images.
 *
 * <p>The values are checked when it is sent, before anything is sent or loaded, as a Fornax4j Server checks them, so the
 * two refuse a request alike: an instruction and an input each non-blank and at most 32768 characters; 2 to 64 labels,
 * distinct, each non-blank and at most 256 characters; a system prompt, if given, non-blank and at most 32768
 * characters; none with a NUL character in it; and images that are PNGs of at most 64 megapixels in all, for a model
 * with {@link Capability#VISION}. The engine refuses a label of more than 64 tokens, once the model is loaded.
 *
 * @param instruction what to decide ("Classify the issue by its kind.")
 * @param input       the text to decide about
 * @param labels      the answers to choose among, in the order a {@link Decision} lists them
 * @param system      a system prompt put before the instruction, or null for none
 * @param images      images the input shows the model, as PNGs ({@link Image#of} reads one), possibly none
 */
public record DecideRequest(String instruction, String input, List<String> labels, String system, List<Image> images) {
    public DecideRequest {
        Objects.requireNonNull(instruction, "instruction");
        Objects.requireNonNull(input, "input");
        labels = List.copyOf(labels);
        images = List.copyOf(images);
    }

    /** The input to decide about by the instruction, among these labels, with no system prompt or images. */
    public static DecideRequest of(String instruction, String input, List<String> labels) {
        return new DecideRequest(instruction, input, labels, null, List.of());
    }

    /** With this system prompt before the instruction (null for none). */
    public DecideRequest withSystem(String system) { return new DecideRequest(instruction, input, labels, system, images); }

    /** With this image shown with the input, after any given already: for a model with {@link Capability#VISION}. */
    public DecideRequest withImage(Image image) {
        List<Image> more = new ArrayList<>(images);
        more.add(Objects.requireNonNull(image, "image"));
        return new DecideRequest(instruction, input, labels, system, more);
    }
}
