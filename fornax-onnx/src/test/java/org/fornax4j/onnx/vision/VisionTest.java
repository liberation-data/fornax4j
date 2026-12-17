package org.fornax4j.onnx.vision;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.BitSet;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

/** The vision adapters' parts that need no model: boxes, NMS, masks and their areas, images and their limits. */
class VisionTest {

    @Test
    void boxOverlap() {
        var a = new Box(0, 0, 10, 10);
        assertEquals(1f, a.iou(a), 1e-6);
        assertEquals(25f / 175f, a.iou(new Box(5, 5, 15, 15)), 1e-6);
        assertEquals(0f, a.iou(new Box(10, 0, 20, 10)));     // touching isn't overlapping
        assertEquals(new Box(0, 0, 5, 5), new Box(-3, -1, 7, 9).clip(5, 5));
        assertThrows(IllegalArgumentException.class, () -> new Box(5, 0, 1, 1));
    }

    /** Clipping to an image of no size is a caller's mistake, refused like a Mask or Rgb of no size, not a 0 box. */
    @Test
    void aBoxClipsOnlyToAnImage() {
        var b = new Box(0, 0, 10, 10);
        assertThrows(IllegalArgumentException.class, () -> b.clip(0, 5));
        assertThrows(IllegalArgumentException.class, () -> b.clip(5, -1));
    }

    @Test
    void nmsKeepsTheBestOfEachOverlappingGroupPerLabel() {
        var found = List.of(
                new Detection("pool", 0.6f, new Box(0, 0, 10, 10)),
                new Detection("pool", 0.9f, new Box(1, 1, 11, 11)),     // overlaps the first: it wins
                new Detection("tree", 0.5f, new Box(1, 1, 11, 11)),     // another label: kept
                new Detection("pool", 0.4f, new Box(50, 50, 60, 60)));  // apart: kept
        var kept = GroundingDino.nms(found, GroundingDino.Options.defaults());
        assertEquals(List.of(found.get(1), found.get(2), found.get(3)), kept);
        assertEquals(1, GroundingDino.nms(found, new GroundingDino.Options(0.3f, 0.5f, 1)).size());
    }

    @Test
    void crossLabelSuppressionIsOffByDefaultAndKeepsTheBestWhenOn() {
        var roof = new Detection("roof", 0.43f, new Box(0, 0, 100, 100));
        var shed = new Detection("shed", 0.30f, new Box(2, 2, 100, 100));      // the same roof, as a shed
        var tree = new Detection("tree", 0.40f, new Box(150, 150, 200, 200));  // apart
        var found = List.of(shed, roof, tree);
        assertEquals(List.of(roof, tree, shed), GroundingDino.nms(found, GroundingDino.Options.defaults()));
        assertEquals(List.of(roof, tree), GroundingDino.nms(found, GroundingDino.Options.defaults().withCrossLabelIou(0.7f)));
    }

    @Test
    void optionsTheirDefaultsAndPerLabelThresholds() {
        var d = GroundingDino.Options.defaults();
        assertEquals(1f, d.maxBoxShare());
        assertEquals(java.util.Map.of(), d.labelThresholds());
        var o = d.withLabelThreshold(" Trampoline ", 0.45f).withMaxBoxShare(0.6f);
        assertEquals(0.45f, o.threshold("trampoline"));
        assertEquals(0.45f, o.threshold("TRAMPOLINE"));
        assertEquals(0.3f, o.threshold("tree"));
        assertEquals(0.6f, o.maxBoxShare());
        assertThrows(IllegalArgumentException.class, () -> d.withMaxBoxShare(0));
        assertThrows(IllegalArgumentException.class, () -> d.withMaxBoxShare(1.5f));
    }

    /** A threshold given to the constructor is found as one from {@link GroundingDino.Options#withLabelThreshold} is. */
    @Test
    void optionsLabelThresholdsAreMatchedHoweverTheyAreSpelt() {
        var o = new GroundingDino.Options(0.3f, 0.5f, 100, java.util.Map.of(" Trampoline ", 0.45f), 1f, 2f);
        assertEquals(0.45f, o.threshold("trampoline"));
        assertEquals(0.45f, o.threshold("Trampoline"));
    }

    /** 0 would otherwise keep every box, as no cap at all. */
    @Test
    void optionsKeepAtLeastOneDetection() {
        assertThrows(IllegalArgumentException.class, () -> new GroundingDino.Options(0.3f, 0.5f, 0));
        assertThrows(IllegalArgumentException.class, () -> new GroundingDino.Options(0.3f, 0.5f, -1));
    }

    /** A BERT uncased tokenizer.json with a few words and the '.' that ends each label; no truncation. */
    static final String TOKENIZER = """
            {"normalizer": {"type": "BertNormalizer", "clean_text": true, "handle_chinese_chars": true,
                            "strip_accents": null, "lowercase": true},
             "pre_tokenizer": {"type": "BertPreTokenizer"},
             "post_processor": {"type": "BertProcessing", "cls": ["[CLS]", 2], "sep": ["[SEP]", 3]},
             "model": {"type": "WordPiece", "unk_token": "[UNK]", "continuing_subword_prefix": "##",
                       "max_input_chars_per_word": 100,
                       "vocab": {"[PAD]": 0, "[UNK]": 1, "[CLS]": 2, "[SEP]": 3, ".": 4, "swimming": 5, "pool": 6,
                                 "roof": 7}}}""";

    /** No model: what is checked before one would run. */
    static GroundingDino dinoWithoutAModel(String tokenizerJson) {
        return new GroundingDino(null, org.fornax4j.onnx.WordPiece.fromTokenizerJson(tokenizerJson), "test");
    }

    @Test
    void aPromptHasOneSpanPerLabelAndRefusesWhatItCantSplit() {
        var dino = dinoWithoutAModel(TOKENIZER);
        var p = dino.prompt(List.of("Swimming Pool", " roof "));
        assertArrayEquals(new long[] {2, 5, 6, 4, 7, 4, 3}, p.encoding().ids());
        assertArrayEquals(new int[] {1, 2}, p.spans()[0]);
        assertArrayEquals(new int[] {4}, p.spans()[1]);
        assertThrows(IllegalArgumentException.class, () -> dino.prompt(List.of()));
        assertThrows(IllegalArgumentException.class, () -> dino.prompt(List.of("  ")));
        assertThrows(IllegalArgumentException.class, () -> dino.prompt(List.of("pool. roof")));
        // only what the normaliser drops (a zero-width space, a control character): no token, so nothing to score
        var empty = assertThrows(IllegalArgumentException.class, () -> dino.prompt(List.of("roof", "​")));
        assertEquals("a label has no word the tokenizer keeps", empty.getMessage());
        assertThrows(IllegalArgumentException.class, () -> dino.prompt(List.of("\u0007")));
        assertThrows(IllegalArgumentException.class, () -> dino.prompt(List.of("pool ".repeat(GroundingDino.MAX_TEXT))));
        // a tokenizer that truncates cuts the second label's '.' off
        var truncating = dinoWithoutAModel(TOKENIZER.replaceFirst("\\{", "{\"truncation\": {\"max_length\": 5}, "));
        var e = assertThrows(IllegalArgumentException.class, () -> truncating.prompt(List.of("pool", "roof")));
        assertEquals("the labels didn't tokenize as one span each", e.getMessage());
        // one that keeps no room for the '.' between [CLS] and [SEP]
        assertThrows(IllegalArgumentException.class,
                () -> dinoWithoutAModel(TOKENIZER.replaceFirst("\\{", "{\"truncation\": {\"max_length\": 2}, ")));
    }

    /** Every label is checked before the model runs once: there is no model here to run. */
    @Test
    void detectChecksEveryLabelFirst() {
        var dino = dinoWithoutAModel(TOKENIZER);
        var image = new Rgb(2, 2, new byte[12]);
        assertThrows(IllegalArgumentException.class, () -> dino.detect(image, List.of(), GroundingDino.Options.defaults()));
        assertThrows(IllegalArgumentException.class,
                () -> dino.detect(image, List.of("pool", "roof."), GroundingDino.Options.defaults()));
    }

    @Test
    void eachAdapterOpensOnlyItsKindOfModel() {
        var o = org.fornax4j.onnx.OrtSession.Options.defaults();
        assertThrows(IllegalArgumentException.class, () -> GroundingDino.open(VisionWeights.SAM2_1_TINY, o));
        assertThrows(IllegalArgumentException.class, () -> Sam2.open(VisionWeights.GROUNDING_DINO_TINY, o));
    }

    static Mask rect(int w, int h, int x0, int y0, int x1, int y1) {
        var b = new BitSet(w * h);
        for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) b.set(y * w + x);
        return new Mask(w, h, b);
    }

    @Test
    void maskAreasAndCover() {
        var roof = rect(100, 100, 10, 10, 50, 50);             // 1600 px
        var tree = rect(100, 100, 40, 40, 70, 70);             // covers 10 x 10 of the roof
        assertEquals(1600, roof.count());
        assertEquals(16.0, roof.squareMetres(0.1), 1e-9);      // 1600 px at 10 cm
        assertEquals(100.0 / 1600, roof.shareCoveredBy(tree), 1e-12);
        assertEquals(1600 + 900 - 100, roof.or(tree).count());
        assertEquals(new Box(10, 10, 50, 50), roof.bounds());
        assertNull(new Mask(4, 4, new BitSet()).bounds());
        assertEquals(0.0, new Mask(100, 100, new BitSet()).shareCoveredBy(roof), 0);
        assertThrows(IllegalArgumentException.class, () -> roof.and(rect(10, 10, 0, 0, 1, 1)));
    }

    /** A pixel's side is a length: a negative one would square to a plausible area, and 0 (an unset size) to none. */
    @Test
    void anAreaNeedsAPixelSize() {
        var roof = rect(100, 100, 10, 10, 50, 50);
        assertThrows(IllegalArgumentException.class, () -> roof.squareMetres(0));
        assertThrows(IllegalArgumentException.class, () -> roof.squareMetres(-0.1));
        assertThrows(IllegalArgumentException.class, () -> roof.squareMetres(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> roof.squareMetres(Double.POSITIVE_INFINITY));
    }

    /** A cover of another size is refused even when this mask is empty, not answered 0 as if it fitted. */
    @Test
    void anEmptyMaskRefusesACoverOfAnotherSize() {
        var empty = new Mask(4, 4, new BitSet());
        var e = assertThrows(IllegalArgumentException.class, () -> empty.shareCoveredBy(rect(100, 100, 0, 0, 1, 1)));
        assertEquals("the masks are different sizes", e.getMessage());
    }

    @Test
    void aMaskHasNoPixelOutsideIt() {
        var bits = new BitSet();
        bits.set(4);   // the fifth pixel of a 2 by 2 mask
        assertThrows(IllegalArgumentException.class, () -> new Mask(2, 2, bits));
    }

    /** A pixel off the side of a row is refused, not read as the next row's first. */
    @Test
    void aMaskRefusesAPixelOutsideIt() {
        var m = rect(2, 2, 0, 1, 1, 2);   // only (0, 1)
        assertTrue(m.get(0, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> m.get(2, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> m.get(-1, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> m.get(0, 2));
    }

    /** A BitSet counts its pixels in an int: a mask with more would read (0, 65536) as (0, 0), its index wrapped. */
    @Test
    void aMaskHasNoMorePixelsThanAnIntCounts() {
        assertThrows(IllegalArgumentException.class, () -> new Mask(65536, 65537, new BitSet()));
        assertEquals(0, new Mask(46340, 46340, new BitSet()).count());   // 2,147,395,600 pixels: just fits
    }

    /** A mask or an image of no size, or an image whose bytes aren't three a pixel, is refused when made. */
    @Test
    void aMaskOrImageNeedsASizeAndItsPixels() {
        assertThrows(IllegalArgumentException.class, () -> new Mask(0, 2, new BitSet()));
        assertThrows(IllegalArgumentException.class, () -> new Mask(2, -1, new BitSet()));
        assertThrows(IllegalArgumentException.class, () -> new Rgb(0, 1, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new Rgb(2, 2, new byte[11]));
        assertThrows(IllegalArgumentException.class, () -> new Rgb(2, 2, new byte[13]));
    }

    @Test
    void aMaskIsACopy() {
        var bits = new BitSet();
        bits.set(0);
        var m = new Mask(2, 2, bits);
        bits.set(1);
        assertEquals(1, m.count());
        m.pixels().set(2);   // nor does changing what it hands out change it
        assertEquals(1, m.count());
    }

    static byte[] png(int w, int h) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    /**
     * A grey image's bytes are each channel's, as Pillow's {@code convert("RGB")} gives them; Java's own conversion treats
     * grey as linear and would brighten 128 to 188.
     */
    @Test
    void aGreyImageKeepsItsValues() throws Exception {
        var grey = new BufferedImage(2, 1, BufferedImage.TYPE_BYTE_GRAY);
        grey.getRaster().setSample(0, 0, 0, 128);
        grey.getRaster().setSample(1, 0, 0, 255);
        var out = new ByteArrayOutputStream();
        ImageIO.write(grey, "png", out);
        assertArrayEquals(bytes(128, 128, 128, 255, 255, 255), Rgb.decode(out.toByteArray(), Rgb.Limits.standard()).rgb());
        assertArrayEquals(bytes(128, 128, 128, 255, 255, 255), Rgb.of(grey).rgb());
    }

    /** A 16-bit grey image keeps each level's high byte, as fornax-sd takes it, not Java's brightened conversion (100 to 168). */
    @Test
    void aSixteenBitGreyImageKeepsItsLevels() throws Exception {
        var grey = new BufferedImage(2, 1, BufferedImage.TYPE_USHORT_GRAY);
        grey.getRaster().setSample(0, 0, 0, 100 << 8);
        grey.getRaster().setSample(1, 0, 0, 0xffff);
        var out = new ByteArrayOutputStream();
        ImageIO.write(grey, "png", out);
        assertArrayEquals(bytes(100, 100, 100, 255, 255, 255), Rgb.decode(out.toByteArray(), Rgb.Limits.standard()).rgb());
    }

    @Test
    void imagesOverTheLimitsAreRefusedBeforeDecoding() throws Exception {
        byte[] small = png(40, 30);
        var rgb = Rgb.decode(small, Rgb.Limits.standard());
        assertEquals(40, rgb.width());
        assertEquals(30, rgb.height());
        assertThrows(Rgb.Refused.class, () -> Rgb.decode(small, new Rgb.Limits(10, 8192, 1_000_000)));
        assertThrows(Rgb.Refused.class, () -> Rgb.decode(small, new Rgb.Limits(1 << 20, 39, 1_000_000)));
        assertThrows(Rgb.Refused.class, () -> Rgb.decode(small, new Rgb.Limits(1 << 20, 8192, 1199)));
        assertThrows(Rgb.Refused.class, () -> Rgb.decode(new byte[] {1, 2, 3}, Rgb.Limits.standard()));
    }

    @Test
    void aFileOverTheByteLimitIsRefusedBeforeItIsRead() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createDirectories(java.nio.file.Path.of("build", "tmp", "vision-test"));
        java.nio.file.Path f = java.nio.file.Files.write(dir.resolve("small.png"), png(40, 30));
        try {
            assertEquals(40, Rgb.read(f, Rgb.Limits.standard()).width());
            assertThrows(Rgb.Refused.class, () -> Rgb.read(f, new Rgb.Limits(10, 8192, 1_000_000)));
            assertThrows(java.io.UncheckedIOException.class, () -> Rgb.read(dir.resolve("missing.png"), Rgb.Limits.standard()));
        } finally {
            java.nio.file.Files.deleteIfExists(f);
        }
    }

    /** A PNG whose header claims 100000 x 100000 pixels is refused from its header, before memory is taken for it. */
    @Test
    void aHeaderThatClaimsAHugeImageIsRefused() throws Exception {
        byte[] p = png(1, 1);
        // IHDR's width and height are at bytes 16..23; its CRC would no longer match, but the size is read first
        java.nio.ByteBuffer.wrap(p).putInt(16, 100_000).putInt(20, 100_000);
        assertThrows(Rgb.Refused.class, () -> Rgb.decode(p, Rgb.Limits.standard()));
    }

    /** A corrupt image that ImageIO's reader fails on with a runtime exception is refused as one it can't read. */
    @Test
    void anImageTheReaderBreaksOnIsRefused() throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "bmp", out);
        byte[] bmp = out.toByteArray();
        bmp[13] = (byte) 0x80;   // the pixels' offset, negative: the BMP reader throws NegativeArraySizeException
        var e = assertThrows(Rgb.Refused.class, () -> Rgb.decode(bmp, Rgb.Limits.standard()));
        assertEquals("the image can't be read", e.getMessage());
    }

    @Test
    void resizeKeepsAFlatImageFlatAndNormalisesPerChannel() {
        byte[] px = new byte[6 * 4 * 3];
        for (int i = 0; i < px.length; i += 3) {
            px[i] = (byte) 255;
            px[i + 1] = (byte) 128;
            px[i + 2] = 0;
        }
        var r = new Rgb(6, 4, px).resize(13, 7);
        for (int i = 0; i < r.rgb().length; i += 3) {
            assertEquals(255, r.rgb()[i] & 0xff);
            assertEquals(128, r.rgb()[i + 1] & 0xff);
            assertEquals(0, r.rgb()[i + 2] & 0xff);
        }
        float[] n = new Rgb(1, 1, new byte[] {(byte) 255, 0, 51}).normalised(new float[] {0.5f, 0, 0.1f}, new float[] {0.5f, 1, 0.5f});
        assertArrayEquals(new float[] {1f, 0f, 0.2f}, n, 1e-6f);
    }

    /**
     * A non-flat image, shrunk one way and grown the other, and resized along one side only: byte for byte what
     * Pillow 12.3's {@code Image.resize(size, Image.BILINEAR)} gives for the same pixels.
     */
    @Test
    void resizeIsPillowsBilinearByteForByte() {
        int w = 7, h = 5;
        byte[] px = new byte[w * h * 3];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) for (int c = 0; c < 3; c++) {
            px[(y * w + x) * 3 + c] = (byte) ((x * 37 + y * 91 + c * 53) % 256);
        }
        var image = new Rgb(w, h, px);
        assertArrayEquals(bytes(55, 108, 147, 130, 168, 168, 163, 134, 104, 138, 145, 128, 131, 142, 99, 95, 116, 169, 95,
                102, 117, 96, 143, 152, 169, 169, 126, 117, 170, 182, 140, 114, 103, 83, 114, 125), image.resize(3, 4).rgb());
        assertArrayEquals(bytes(79, 132, 127, 96, 123, 144, 114, 114, 158, 101, 138, 115, 108, 161, 109, 132, 185, 133, 156,
                142, 150, 151, 127, 147, 108, 151, 119, 121, 124, 134, 138, 98, 151, 87, 140, 135, 104, 130, 152, 122, 122,
                166, 109, 146, 131, 116, 139, 129, 140, 111, 153, 112, 128, 110, 102, 147, 95, 119, 171, 119, 141, 137, 142,
                158, 106, 159), image.resize(11, 2).rgb());
        assertArrayEquals(bytes(39, 92, 145, 76, 129, 182, 113, 166, 109, 150, 203, 146, 187, 130, 183, 114, 167, 74, 151,
                58, 111, 125, 178, 89, 162, 73, 126, 57, 110, 106, 94, 147, 143, 131, 127, 123, 111, 164, 160, 148, 144, 197,
                69, 122, 175, 106, 159, 212, 143, 196, 103, 180, 87, 140, 71, 124, 67, 108, 161, 104, 145, 88, 141),
                image.resize(7, 3).rgb());
    }

    private static byte[] bytes(int... values) {
        byte[] b = new byte[values.length];
        for (int i = 0; i < b.length; i++) b[i] = (byte) values[i];
        return b;
    }

    @Test
    void samsUpsamplingIsTorchsBilinear() {
        // 2x2 -> 4x4, align_corners=False: the corners stay, the middle interpolates by quarters
        float[] out = Sam2.bilinear(new float[] {0, 4, 8, 12}, 2, 2, 4, 4);
        assertArrayEquals(new float[] {0, 1, 3, 4, 2, 3, 5, 6, 6, 7, 9, 10, 8, 9, 11, 12}, out, 1e-6f);
        assertArrayEquals(new float[] {6}, Sam2.bilinear(new float[] {0, 4, 8, 12}, 2, 2, 1, 1), 1e-6f);
    }
}
