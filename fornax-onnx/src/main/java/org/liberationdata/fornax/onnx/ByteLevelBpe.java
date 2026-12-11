package org.liberationdata.fornax.onnx;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.liberationdata.fornax.Json;

/**
 * GPT-2's byte-level BPE tokenizer, in plain Java: what Hugging Face's {@code tokenizers} does for a tokenizer.json with
 * no normalizer, a {@code ByteLevel} pre-tokenizer and decoder, and a {@code BPE} model, as BART's and RoBERTa's have
 * (Florence-2's is BART's, with its task and {@code <loc_N>} tokens added).
 *
 * <p>Encoding finds the added tokens first, the longest at each place, then splits the text between them with GPT-2's
 * pattern, maps each piece's UTF-8 bytes to the printable characters the vocabulary is written in, and merges them by
 * the merges' ranks, lowest first and leftmost among equals. No special tokens are added around the text: a caller
 * that wants {@code <s>} and {@code </s>} writes them, as Florence-2's processor does. Decoding is the reverse, every
 * token kept; bytes that aren't UTF-8 become U+FFFD, as {@code tokenizers} decodes them.
 *
 * <p>Only that configuration is read; any other tokenizer.json is refused rather than tokenized differently.
 */
public final class ByteLevelBpe {

    /**
     * GPT-2's pre-tokenizer pattern, as {@code tokenizers}' ByteLevel uses it: contractions, letters, numbers and other
     * characters, each with the space before it, and runs of whitespace. {@code \s} is Unicode's whitespace there.
     */
    static final Pattern SPLIT = Pattern.compile(
            "'s|'t|'re|'ve|'m|'ll|'d| ?\\p{L}+| ?\\p{N}+| ?[^\\s\\p{L}\\p{N}]+|\\s+(?!\\S)|\\s+",
            Pattern.UNICODE_CHARACTER_CLASS);

    /** A token the tokenizer.json adds to the vocabulary, matched in the text before anything else. */
    record Added(String content, int id, boolean lstrip, boolean rstrip) {}

    private final Map<String, Integer> vocab;
    private final String[] tokens;
    private final Map<String, Integer> ranks;
    private final List<Added> added;
    private final Map<Integer, Added> addedById = new HashMap<>();
    /** The added tokens by their first character, so that the text is searched only where one may start. */
    private final Map<Character, List<Added>> addedByFirst = new HashMap<>();

    private ByteLevelBpe(Map<String, Integer> vocab, Map<String, Integer> ranks, List<Added> added) {
        this.vocab = vocab;
        this.ranks = ranks;
        this.added = added;
        int size = 0;
        for (int id : vocab.values()) size = Math.max(size, id + 1);
        for (var a : added) size = Math.max(size, a.id() + 1);
        tokens = new String[size];
        vocab.forEach((t, id) -> tokens[id] = t);
        for (var a : added) {
            if (a.content().isEmpty()) throw new IllegalArgumentException("an empty added token");
            tokens[a.id()] = a.content();
            addedById.put(a.id(), a);
            addedByFirst.computeIfAbsent(a.content().charAt(0), c -> new ArrayList<>()).add(a);
        }
    }

    /** Reads a tokenizer.json's text; it must be the byte-level BPE configuration this class implements. */
    @SuppressWarnings("unchecked")
    public static ByteLevelBpe fromTokenizerJson(String json) {
        var doc = (Map<String, Object>) Json.parse(json);
        var model = (Map<String, Object>) doc.get("model");
        if (doc.get("normalizer") != null || !byteLevelPreTokenizer(doc.get("pre_tokenizer"))
                || !byteLevelDecoder(doc.get("decoder"))
                || model == null || !"BPE".equals(model.get("type")) || model.get("dropout") != null
                || !"".equals(orEmpty(model.get("continuing_subword_prefix")))
                || !"".equals(orEmpty(model.get("end_of_word_suffix")))
                || Boolean.TRUE.equals(model.get("byte_fallback")) || Boolean.TRUE.equals(model.get("ignore_merges"))) {
            throw new IllegalArgumentException("not a byte-level BPE tokenizer");
        }
        var vocab = new HashMap<String, Integer>();
        ((Map<String, Object>) model.get("vocab")).forEach((k, v) -> vocab.put(k, ((Number) v).intValue()));
        var ranks = new HashMap<String, Integer>();
        var merges = (List<Object>) model.get("merges");
        for (int r = 0; r < merges.size(); r++) {
            // "a b" in older files, ["a", "b"] in newer ones
            String pair = merges.get(r) instanceof List<?> l ? l.get(0) + " " + l.get(1) : (String) merges.get(r);
            ranks.putIfAbsent(pair, r);
        }
        var added = new ArrayList<Added>();
        for (var o : (List<Object>) doc.getOrDefault("added_tokens", List.of())) {
            var t = (Map<String, Object>) o;
            if (Boolean.TRUE.equals(t.get("single_word"))) throw new IllegalArgumentException("a single-word added token");
            added.add(new Added((String) t.get("content"), ((Number) t.get("id")).intValue(),
                    Boolean.TRUE.equals(t.get("lstrip")), Boolean.TRUE.equals(t.get("rstrip"))));
        }
        return new ByteLevelBpe(vocab, ranks, List.copyOf(added));
    }

    private static Object orEmpty(Object o) {
        return o == null ? "" : o;
    }

    /** A ByteLevel pre-tokenizer that splits with GPT-2's pattern and adds no space before the text. */
    private static boolean byteLevelPreTokenizer(Object o) {
        return o instanceof Map<?, ?> m && "ByteLevel".equals(m.get("type"))
                && !Boolean.TRUE.equals(m.get("add_prefix_space")) && !Boolean.FALSE.equals(m.get("use_regex"));
    }

    /** A ByteLevel decoder: its other settings are about offsets, which decoding doesn't use. */
    private static boolean byteLevelDecoder(Object o) {
        return o instanceof Map<?, ?> m && "ByteLevel".equals(m.get("type"));
    }

    /** The id of a token, as the vocabulary or the added tokens spell it, or -1. */
    public int id(String token) {
        for (var a : added) if (a.content().equals(token)) return a.id();
        return vocab.getOrDefault(token, -1);
    }

    /** Encodes {@code text}, with no special tokens added around it. */
    public long[] encode(String text) {
        var ids = new ArrayList<Integer>();
        int from = 0;
        while (from <= text.length()) {
            var m = nextAdded(text, from);
            String between = text.substring(from, m == null ? text.length() : m.start);
            for (Matcher p = SPLIT.matcher(between); p.find(); ) bpe(bytesAsChars(p.group()), ids);
            if (m == null) break;
            ids.add(m.token.id());
            from = m.end;
        }
        return ids.stream().mapToLong(Integer::longValue).toArray();
    }

    /** Where an added token was found: its span, widened over the whitespace it strips. */
    private record Found(Added token, int start, int end) {}

    /** The leftmost added token at or after {@code from}, the longest there, as {@code tokenizers}' matcher finds it. */
    private Found nextAdded(String text, int from) {
        for (int i = from; i < text.length(); i++) {
            Added best = null;
            for (var a : addedByFirst.getOrDefault(text.charAt(i), List.of())) {
                if (text.startsWith(a.content(), i) && (best == null || a.content().length() > best.content().length())) best = a;
            }
            if (best == null) continue;
            int start = i, end = i + best.content().length();
            if (best.lstrip()) while (start > from && whiteSpace(text.charAt(start - 1))) start--;
            if (best.rstrip()) while (end < text.length() && whiteSpace(text.charAt(end))) end++;
            return new Found(best, start, end);
        }
        return null;
    }

    /** Unicode's White_Space, which Rust's {@code char::is_whitespace} is and Java's {@code isWhitespace} isn't quite. */
    static boolean whiteSpace(char c) {
        return (c >= 9 && c <= 13) || c == ' ' || c == 0x85 || c == 0xA0 || c == 0x1680 || (c >= 0x2000 && c <= 0x200A)
                || c == 0x2028 || c == 0x2029 || c == 0x202F || c == 0x205F || c == 0x3000;
    }

    /** A pair that may merge: the symbol at {@code left} and the one after it, as they were when it was queued. */
    private record Merge(int rank, int left, String a, String b) {}

    /**
     * Merges one pre-token, already in the vocabulary's characters, and adds its ids. The pairs wait in a queue by rank,
     * then by place, as in {@code tokenizers}: a pair that a merge beside it has since changed is skipped when it comes
     * up. So a pre-token of n characters takes O(n log n), however long a run of letters the text has.
     */
    private void bpe(String word, List<Integer> out) {
        int[] cps = word.codePoints().toArray();
        int n = cps.length;
        var symbols = new String[n];
        var next = new int[n];
        var prev = new int[n];
        for (int i = 0; i < n; i++) {
            symbols[i] = Character.toString(cps[i]);
            next[i] = i + 1;
            prev[i] = i - 1;
        }
        var queue = new PriorityQueue<Merge>(
                Comparator.comparingInt(Merge::rank).thenComparingInt(Merge::left));
        for (int i = 0; i + 1 < n; i++) queue(queue, symbols, i, i + 1);
        while (!queue.isEmpty()) {
            var m = queue.poll();
            int l = m.left(), r = l < n ? next[l] : n;
            // skip a pair that is gone: its left symbol merged away or grown, or its right one changed
            if (!m.a().equals(symbols[l]) || r >= n || !m.b().equals(symbols[r])) continue;
            symbols[l] = m.a() + m.b();
            symbols[r] = null;
            next[l] = next[r];
            if (next[r] < n) prev[next[r]] = l;
            if (prev[l] >= 0) queue(queue, symbols, prev[l], l);
            if (next[l] < n) queue(queue, symbols, l, next[l]);
        }
        for (int i = 0; i < n; i = next[i]) {
            Integer id = vocab.get(symbols[i]);
            if (id == null) throw new IllegalStateException("the vocabulary has no " + symbols[i] + ", which byte-level BPE needs");
            out.add(id);
        }
    }

    private void queue(PriorityQueue<Merge> queue, String[] symbols, int left, int right) {
        Integer rank = ranks.get(symbols[left] + " " + symbols[right]);
        if (rank != null) queue.add(new Merge(rank, left, symbols[left], symbols[right]));
    }

    /**
     * Decodes {@code ids}, special tokens and all, as {@code tokenizers}' ByteLevel decoder does: each token's characters
     * back to the bytes they stand for (a token with a character outside that mapping, as an added token may have, as
     * its own UTF-8), then all the bytes as UTF-8, each malformed sequence as U+FFFD.
     *
     * @throws IllegalArgumentException for an id outside the vocabulary
     */
    public String decode(long[] ids) {
        var bytes = new ByteArrayOutputStream();
        for (long id : ids) {
            if (id < 0 || id >= tokens.length || tokens[(int) id] == null) throw new IllegalArgumentException("no token " + id);
            String t = tokens[(int) id];
            byte[] b = charsAsBytes(t);
            bytes.writeBytes(b != null ? b : t.getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /** The token of {@code id}, as the vocabulary writes it, or null. */
    String token(int id) {
        return id >= 0 && id < tokens.length ? tokens[id] : null;
    }

    /** Whether {@code id} is an added token: one of the model's special or task tokens. */
    boolean isAdded(int id) {
        return addedById.containsKey(id);
    }

    // ---- GPT-2's mapping of bytes to printable characters, so that every byte is a character the vocabulary can name

    private static final char[] BYTE_CHAR = new char[256];
    private static final Map<Character, Integer> CHAR_BYTE = new HashMap<>();

    static {
        int n = 0;
        for (int b = 0; b < 256; b++) {
            boolean printable = (b >= '!' && b <= '~') || (b >= 0xA1 && b <= 0xAC) || (b >= 0xAE && b <= 0xFF);
            BYTE_CHAR[b] = printable ? (char) b : (char) (256 + n++);
            CHAR_BYTE.put(BYTE_CHAR[b], b);
        }
    }

    static String bytesAsChars(String text) {
        var sb = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) sb.append(BYTE_CHAR[b & 0xff]);
        return sb.toString();
    }

    /** The bytes {@code token}'s characters stand for, or null if one of them stands for none. */
    private static byte[] charsAsBytes(String token) {
        byte[] out = new byte[token.length()];
        for (int i = 0; i < token.length(); i++) {
            Integer b = CHAR_BYTE.get(token.charAt(i));
            if (b == null) return null;
            out[i] = (byte) (int) b;
        }
        return out;
    }
}
