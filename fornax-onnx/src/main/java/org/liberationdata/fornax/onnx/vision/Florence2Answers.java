package org.liberationdata.fornax.onnx.vision;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Florence-2's generated text read into a task's answer, as transformers' {@code Florence2Processor.post_process_generation}
 * reads it (transformers 5.26): the same patterns, the same stripping, the same rounding of {@code <loc_N>} bins to
 * pixels, so that an answer here is the answer there for the same text.
 *
 * <p>Python's regular expressions and string methods differ from Java's in small ways that matter here: Python's
 * {@code .} stops only at {@code \n} ({@link Pattern#UNIX_LINES}), its {@code \d} and {@code \s} are Unicode's
 * ({@link Pattern#UNICODE_CHARACTER_CLASS}, and {@code \s} adds the four information separators, as
 * {@code str.isspace} does), and {@code str.strip} strips what {@code str.isspace} calls space.
 */
final class Florence2Answers {

    private Florence2Answers() {}

    private static final int FLAGS = Pattern.UNIX_LINES | Pattern.UNICODE_CHARACTER_CLASS;
    private static final String SPACE = "[\\s\\x1c-\\x1f]";

    /** A phrase and the four or more bins after it: {@code description_with_bboxes}. */
    static final Pattern PHRASE = Pattern.compile("([^<]+(?:<loc_\\d+>){4,})", FLAGS);
    /** The phrase's words, up to its first box or tag. */
    static final Pattern PHRASE_TEXT = Pattern.compile("^" + SPACE + "*(.*?)(?=<od>|</od>|<box>|</box>|<bbox>|</bbox>|<loc_)", FLAGS);
    static final Pattern BOX = Pattern.compile("<loc_(\\d+)><loc_(\\d+)><loc_(\\d+)><loc_(\\d+)>", FLAGS);
    /** A line of text and its quadrilateral's eight bins: {@code ocr}. */
    static final Pattern LINE = Pattern.compile("(.+?)" + "<loc_(\\d+)>".repeat(8), FLAGS);

    /** The bins a box or quadrilateral's coordinates are given in, across and down. */
    static final int BINS = 1000;

    /** {@code text}, the generated tokens decoded with their special tokens, read as {@code task}'s answer. */
    static Florence2.Answer answer(Florence2.Task task, String text, int width, int height) {
        return switch (task) {
            case CAPTION, DETAILED_CAPTION, MORE_DETAILED_CAPTION, OCR ->
                    new Florence2.Text(strip(text.replace("<s>", "").replace("</s>", "")));
            case OD, DENSE_REGION_CAPTION -> new Florence2.Boxes(boxes(text, width, height));
            case OCR_WITH_REGION -> new Florence2.Lines(lines(text, width, height));
        };
    }

    /** {@code parse_description_with_bboxes_from_text_and_spans}: every box of every phrase, with the phrase. */
    static List<Florence2.Labelled> boxes(String text, int width, int height) {
        text = text.replace("<s>", "").replace("</s>", "").replace("<pad>", "");
        var out = new ArrayList<Florence2.Labelled>();
        for (Matcher p = PHRASE.matcher(text); p.find(); ) {
            String phrase = replaceFirst(replaceFirst(p.group(1), "<ground>"), "<obj>");
            if (phrase.isEmpty()) continue;
            Matcher words = PHRASE_TEXT.matcher(phrase);
            if (!words.find()) continue;
            String label = ascii(strip(words.group()));
            for (Matcher b = BOX.matcher(phrase); b.find(); ) {
                long[] bins = bins(b, 4);
                if (bins == null) continue;
                float x0 = dequantize(bins[0], width), y0 = dequantize(bins[1], height);
                float x1 = dequantize(bins[2], width), y1 = dequantize(bins[3], height);
                // the model may give the corners the wrong way round; the processor keeps them as given, a Box doesn't
                out.add(new Florence2.Labelled(label, new Box(Math.min(x0, x1), Math.min(y0, y1), Math.max(x0, x1), Math.max(y0, y1))));
            }
        }
        return List.copyOf(out);
    }

    /** {@code parse_ocr_from_text_and_spans}, with no area threshold (the processor config's is 0). */
    static List<Florence2.Line> lines(String text, int width, int height) {
        text = text.replace("<s>", "").replace("</s>", "").replace("<pad>", "");
        var out = new ArrayList<Florence2.Line>();
        for (Matcher m = LINE.matcher(text); m.find(); ) {
            long[] bins = new long[8];
            boolean ok = true;
            for (int i = 0; i < 8 && ok; i++) {
                bins[i] = parse(m.group(i + 2));
                ok = bins[i] >= 0;
            }
            if (!ok) continue;
            float[] q = new float[8];
            for (int i = 0; i < 8; i++) q[i] = dequantize(bins[i], i % 2 == 0 ? width : height);
            out.add(new Florence2.Line(strip(m.group(1)), new Quad(q[0], q[1], q[2], q[3], q[4], q[5], q[6], q[7])));
        }
        return List.copyOf(out);
    }

    private static long[] bins(Matcher m, int n) {
        long[] out = new long[n];
        for (int i = 0; i < n; i++) if ((out[i] = parse(m.group(i + 1))) < 0) return null;
        return out;
    }

    /** A bin's digits, any script's as Python's {@code int} reads them; -1 for one too long for a long. */
    private static long parse(String digits) {
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * A bin's pixel: its centre, {@code (bin + 0.5) * size / 1000}, truncated, as the processor's {@code dequantize}
     * computes it: in float32 (the bin as a float tensor, the bin's width as a float32 scalar), then {@code .int()}.
     */
    static int dequantize(long bin, int size) {
        return (int) (((float) bin + 0.5f) * (float) ((double) size / BINS));
    }

    /** Python's {@code str.replace(old, "", 1)}. */
    private static String replaceFirst(String s, String old) {
        int i = s.indexOf(old);
        return i < 0 ? s : s.substring(0, i) + s.substring(i + old.length());
    }

    /** Python's {@code encode("ascii", "ignore").decode("ascii")}: every character outside ASCII dropped. */
    static String ascii(String s) {
        var sb = new StringBuilder(s.length());
        s.codePoints().filter(c -> c < 128).forEach(sb::appendCodePoint);
        return sb.toString();
    }

    /** Python's {@code str.strip()}: what {@code str.isspace} calls space, from both ends. */
    static String strip(String s) {
        int from = 0, to = s.length();
        while (from < to && pythonSpace(s.charAt(from))) from++;
        while (to > from && pythonSpace(s.charAt(to - 1))) to--;
        return s.substring(from, to);
    }

    /** {@code str.isspace} for one character: Java's whitespace, and the no-break spaces and NEL it leaves out. */
    static boolean pythonSpace(char c) {
        return Character.isWhitespace(c) || c == 0x85 || c == 0xA0 || c == 0x2007 || c == 0x202F;
    }
}
