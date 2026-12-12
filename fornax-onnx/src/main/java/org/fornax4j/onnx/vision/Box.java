package org.fornax4j.onnx.vision;

/** A box in an image's pixels: left, top, right, bottom, with {@code x0 <= x1} and {@code y0 <= y1}. */
public record Box(float x0, float y0, float x1, float y1) {

    public Box {
        if (!(x0 <= x1 && y0 <= y1)) throw new IllegalArgumentException("a box's corners are the wrong way round");
    }

    public float width() {
        return x1 - x0;
    }

    public float height() {
        return y1 - y0;
    }

    public float area() {
        return width() * height();
    }

    /** Intersection over union with {@code o}; 0 when either is empty. */
    public float iou(Box o) {
        float iw = Math.min(x1, o.x1) - Math.max(x0, o.x0), ih = Math.min(y1, o.y1) - Math.max(y0, o.y0);
        if (iw <= 0 || ih <= 0) return 0;
        float inter = iw * ih, union = area() + o.area() - inter;
        return union <= 0 ? 0 : inter / union;
    }

    /** Clipped to an image {@code w} by {@code h}; an image of no size is refused, as {@link Mask} and {@link Rgb} do. */
    public Box clip(int w, int h) {
        if (w <= 0 || h <= 0) throw new IllegalArgumentException("an image needs a width and a height");
        return new Box(clamp(x0, w), clamp(y0, h), clamp(x1, w), clamp(y1, h));
    }

    private static float clamp(float v, int max) {
        return Math.max(0, Math.min(max, v));
    }
}
