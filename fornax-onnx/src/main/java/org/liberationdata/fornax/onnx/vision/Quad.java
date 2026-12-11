package org.liberationdata.fornax.onnx.vision;

/**
 * Four corners in an image's pixels, in the order the model gave them: text on a slant or in perspective has no
 * upright {@link Box}. Florence-2 gives a line of text's corners clockwise from its top left.
 */
public record Quad(float x1, float y1, float x2, float y2, float x3, float y3, float x4, float y4) {

    /** The upright box around the four corners. */
    public Box bounds() {
        return new Box(Math.min(Math.min(x1, x2), Math.min(x3, x4)), Math.min(Math.min(y1, y2), Math.min(y3, y4)),
                Math.max(Math.max(x1, x2), Math.max(x3, x4)), Math.max(Math.max(y1, y2), Math.max(y3, y4)));
    }
}
