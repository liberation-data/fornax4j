package org.liberationdata.fornax.onnx.vision;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.image.BufferedImage;
import java.util.BitSet;
import java.util.Random;

/**
 * An aerial scene drawn for the tests, so they need no photograph of anyone's property: 640 by 640 pixels at 10 cm a
 * pixel, a lawn, a pool with its coping, a hip roof, trees with shadows and a driveway, from a fixed seed. Where each
 * thing is drawn is known, so a test can say exactly what a model should have found.
 */
final class SyntheticScene {

    static final int SIDE = 640;
    static final double METRES_PER_PIXEL = 0.1;
    /** The pool's water: 140 by 80 pixels, 14 by 8 m. */
    static final Box POOL = new Box(90, 70, 230, 150);
    /** The roof: 230 by 150 pixels. */
    static final Box ROOF = new Box(220, 250, 450, 400);
    /** The tree over the roof's north-east corner: a circle of radius 60 at (450, 250). */
    static final int TREE_X = 450, TREE_Y = 250, TREE_R = 60;

    private SyntheticScene() {}

    static Rgb draw() {
        return Rgb.of(image());
    }

    /** The scene as an image, to encode: what an app would send a detector as a PNG. */
    static BufferedImage image() {
        var img = new BufferedImage(SIDE, SIDE, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        var rnd = new Random(42);
        // lawn, mottled
        for (int y = 0; y < SIDE; y += 4) {
            for (int x = 0; x < SIDE; x += 4) {
                int v = rnd.nextInt(24);
                g.setColor(new Color(96 + v, 130 + v, 58 + v / 2));
                g.fillRect(x, y, 4, 4);
            }
        }
        // driveway and road
        g.setColor(new Color(190, 186, 178));
        g.fillRect(120, 380, 70, 260);
        g.setColor(new Color(60, 62, 66));
        g.fillRect(0, 590, SIDE, 50);
        // the pool: coping, then water with a lighter edge
        g.setColor(new Color(214, 208, 196));
        g.fillRect((int) POOL.x0() - 10, (int) POOL.y0() - 10, (int) POOL.width() + 20, (int) POOL.height() + 20);
        g.setColor(new Color(40, 170, 220));
        g.fillRect((int) POOL.x0(), (int) POOL.y0(), (int) POOL.width(), (int) POOL.height());
        g.setColor(new Color(90, 200, 235));
        g.setStroke(new BasicStroke(4));
        g.drawRect((int) POOL.x0() + 2, (int) POOL.y0() + 2, (int) POOL.width() - 4, (int) POOL.height() - 4);
        // the roof: a hip roof's four faces, a little shaded
        int x0 = (int) ROOF.x0(), y0 = (int) ROOF.y0(), x1 = (int) ROOF.x1(), y1 = (int) ROOF.y1(), mid = (y0 + y1) / 2;
        g.setColor(new Color(40, 50, 40, 120));
        g.fillRect(x0 + 8, y0 + 8, x1 - x0, y1 - y0);   // its shadow
        g.setColor(new Color(150, 154, 160));
        g.fillPolygon(new int[] {x0, x1, x1 - 75, x0 + 75}, new int[] {y0, y0, mid, mid}, 4);
        g.setColor(new Color(120, 124, 130));
        g.fillPolygon(new int[] {x0, x0 + 75, x1 - 75, x1}, new int[] {y1, mid, mid, y1}, 4);
        g.setColor(new Color(135, 139, 146));
        g.fillPolygon(new int[] {x0, x0 + 75, x0}, new int[] {y0, mid, y1}, 3);
        g.fillPolygon(new int[] {x1, x1 - 75, x1}, new int[] {y0, mid, y1}, 3);
        // trees, with shadows, the first over the roof's corner
        int[][] trees = {{TREE_X, TREE_Y, TREE_R}, {520, 100, 45}, {80, 470, 40}, {560, 520, 50}};
        for (int[] t : trees) {
            g.setColor(new Color(20, 40, 20, 110));
            g.fill(new Ellipse2D.Double(t[0] - t[2] + 10, t[1] - t[2] + 10, 2 * t[2], 2 * t[2]));
        }
        for (int[] t : trees) {
            for (int k = 0; k < 60; k++) {
                double a = rnd.nextDouble() * 2 * Math.PI, r = Math.sqrt(rnd.nextDouble()) * t[2] * 0.8;
                int s = (int) (t[2] * (0.25 + rnd.nextDouble() * 0.25));
                int v = rnd.nextInt(30);
                g.setColor(new Color(34 + v, 92 + v, 34 + v / 2));
                g.fill(new Ellipse2D.Double(t[0] + r * Math.cos(a) - s, t[1] + r * Math.sin(a) - s, 2 * s, 2 * s));
            }
        }
        g.dispose();
        return img;
    }

    /** The pool's water as a mask. */
    static Mask poolMask() {
        var b = new BitSet(SIDE * SIDE);
        for (int y = (int) POOL.y0(); y < POOL.y1(); y++) for (int x = (int) POOL.x0(); x < POOL.x1(); x++) b.set(y * SIDE + x);
        return new Mask(SIDE, SIDE, b);
    }

    /** IoU of two masks. */
    static double iou(Mask a, Mask b) {
        int union = a.or(b).count();
        return union == 0 ? 0 : (double) a.and(b).count() / union;
    }
}
