package org.fornax4j.onnx;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fornax4j.Json;

/**
 * BERT's uncased WordPiece tokenizer, in plain Java: what Hugging Face's {@code tokenizers} does for a tokenizer.json
 * with a {@code BertNormalizer}, a {@code BertPreTokenizer}, a {@code WordPiece} model and BERT's [CLS] … [SEP]
 * post-processor, as sentence-transformers' MiniLM has. No native library, unlike DJL's, which loads Hugging Face's Rust code through JNI.
 *
 * <p>Only that configuration is read; any other tokenizer.json is refused rather than tokenized differently.
 */
public final class WordPiece {

    /** One encoded text: ids with [CLS] and [SEP] around them, the attention mask, and the token type ids. */
    public record Encoding(long[] ids, long[] attentionMask, long[] typeIds) {}

    private final Map<String, Integer> vocab;
    private final int unk, cls, sep;
    private final int maxLength;
    private final int maxCharsPerWord;
    private final String prefix;

    private WordPiece(Map<String, Integer> vocab, String unk, int maxLength, int maxCharsPerWord, String prefix) {
        this.vocab = vocab;
        this.unk = id(vocab, unk);
        this.cls = id(vocab, "[CLS]");
        this.sep = id(vocab, "[SEP]");
        this.maxLength = maxLength;
        this.maxCharsPerWord = maxCharsPerWord;
        this.prefix = prefix;
    }

    private static int id(Map<String, Integer> vocab, String token) {
        Integer id = vocab.get(token);
        if (id == null) throw new IllegalArgumentException("the vocabulary has no " + token);
        return id;
    }

    /** Reads a tokenizer.json; it must be the uncased BERT configuration this class implements. */
    @SuppressWarnings("unchecked")
    public static WordPiece fromTokenizerJson(Path file) throws IOException {
        return fromTokenizerJson(Files.readString(file));
    }

    /** As {@link #fromTokenizerJson(Path)}, from the file's text. */
    @SuppressWarnings("unchecked")
    public static WordPiece fromTokenizerJson(String json) {
        var doc = (Map<String, Object>) Json.parse(json);
        var normalizer = (Map<String, Object>) doc.get("normalizer");
        var pre = (Map<String, Object>) doc.get("pre_tokenizer");
        var model = (Map<String, Object>) doc.get("model");
        if (normalizer == null || !"BertNormalizer".equals(normalizer.get("type"))
                || !Boolean.TRUE.equals(normalizer.get("lowercase"))
                || !Boolean.TRUE.equals(normalizer.get("clean_text"))
                || !Boolean.TRUE.equals(normalizer.get("handle_chinese_chars"))
                || !(normalizer.get("strip_accents") == null || Boolean.TRUE.equals(normalizer.get("strip_accents")))
                || pre == null || !"BertPreTokenizer".equals(pre.get("type"))
                || model == null || !"WordPiece".equals(model.get("type"))) {
            throw new IllegalArgumentException("not an uncased BERT WordPiece tokenizer");
        }
        var vocab = new HashMap<String, Integer>();
        ((Map<String, Object>) model.get("vocab")).forEach((k, v) -> vocab.put(k, ((Number) v).intValue()));
        if (!bertPostProcessor(doc.get("post_processor"), vocab)) {
            throw new IllegalArgumentException("not BERT's [CLS] ... [SEP] post-processor");
        }
        int maxLength = Integer.MAX_VALUE;
        if (doc.get("truncation") instanceof Map<?, ?> t && t.get("max_length") instanceof Number n) {
            maxLength = n.intValue();
        }
        return new WordPiece(vocab, (String) model.get("unk_token"), maxLength,
                ((Number) model.get("max_input_chars_per_word")).intValue(),
                (String) model.get("continuing_subword_prefix"));
    }

    private static final Object BERT_SINGLE = Json.parse("""
            [{"SpecialToken": {"id": "[CLS]", "type_id": 0}}, {"Sequence": {"id": "A", "type_id": 0}},
             {"SpecialToken": {"id": "[SEP]", "type_id": 0}}]""");

    /** A {@code BertProcessing}, or a {@code TemplateProcessing} with BERT's single template, on the vocabulary's ids. */
    private static boolean bertPostProcessor(Object post, Map<String, Integer> vocab) {
        if (!(post instanceof Map<?, ?> p)) return false;
        if ("BertProcessing".equals(p.get("type"))) {
            return special(vocab, "[CLS]").equals(p.get("cls")) && special(vocab, "[SEP]").equals(p.get("sep"));
        }
        return "TemplateProcessing".equals(p.get("type")) && BERT_SINGLE.equals(p.get("single"))
                && p.get("special_tokens") instanceof Map<?, ?> s
                && s.get("[CLS]") instanceof Map<?, ?> c && special(vocab, "[CLS]").subList(1, 2).equals(c.get("ids"))
                && s.get("[SEP]") instanceof Map<?, ?> e && special(vocab, "[SEP]").subList(1, 2).equals(e.get("ids"));
    }

    /** {@code [token, id]} as BertProcessing writes it, the id as {@link Json} reads one. */
    private static List<Object> special(Map<String, Integer> vocab, String token) {
        Integer id = vocab.get(token);
        return java.util.Arrays.asList(token, id == null ? null : (Object) id.longValue());
    }

    /** Encodes one text, truncated to the tokenizer's maximum length with [CLS] and [SEP] included; no padding. */
    public Encoding encode(String text) {
        var tokens = new ArrayList<Integer>();
        for (String word : preTokenize(normalize(text))) wordPiece(word, tokens);
        int keep = Math.min(tokens.size(), Math.max(0, maxLength - 2));
        long[] ids = new long[keep + 2];
        ids[0] = cls;
        for (int i = 0; i < keep; i++) ids[i + 1] = tokens.get(i);
        ids[keep + 1] = sep;
        long[] mask = new long[ids.length];
        java.util.Arrays.fill(mask, 1);
        return new Encoding(ids, mask, new long[ids.length]);
    }

    // ---- BertNormalizer: clean, space out CJK, strip accents, lowercase

    static String normalize(String text) {
        var sb = new StringBuilder(text.length());
        text.codePoints().forEach(c -> {
            if (c == 0 || c == 0xfffd || isControl(c)) return;
            if (isWhitespace(c)) {
                sb.append(' ');
            } else if (isChinese(c)) {
                sb.append(' ').appendCodePoint(c).append(' ');
            } else {
                sb.appendCodePoint(c);
            }
        });
        String nfd = Normalizer.normalize(sb, Normalizer.Form.NFD);
        // Lower-cased one code point at a time, as Hugging Face's is: String.toLowerCase would make a word-final
        // capital sigma a final sigma, which the vocabulary splits differently.
        var stripped = new StringBuilder(nfd.length());
        nfd.codePoints().filter(c -> Character.getType(c) != Character.NON_SPACING_MARK)
                .forEach(c -> stripped.appendCodePoint(Character.toLowerCase(c)));
        return stripped.toString();
    }

    private static boolean isWhitespace(int c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || Character.getType(c) == Character.SPACE_SEPARATOR;
    }

    private static boolean isControl(int c) {
        if (c == '\t' || c == '\n' || c == '\r') return false;
        int t = Character.getType(c);
        // As Hugging Face's: an unassigned code point is kept (it becomes [UNK]); a private-use one is dropped.
        // Java's and Rust's Unicode versions can differ on characters assigned recently.
        return t == Character.CONTROL || t == Character.FORMAT || t == Character.PRIVATE_USE
                || t == Character.SURROGATE;
    }

    private static boolean isChinese(int c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF) || (c >= 0x20000 && c <= 0x2A6DF)
                || (c >= 0x2A700 && c <= 0x2B73F) || (c >= 0x2B740 && c <= 0x2B81F) || (c >= 0x2B920 && c <= 0x2CEAF)
                || (c >= 0xF900 && c <= 0xFAFF) || (c >= 0x2F800 && c <= 0x2FA1F);
    }

    // ---- BertPreTokenizer: split on whitespace, and each punctuation character on its own

    static List<String> preTokenize(String text) {
        var words = new ArrayList<String>();
        var cur = new StringBuilder();
        text.codePoints().forEach(c -> {
            if (Character.isWhitespace(c) || Character.getType(c) == Character.SPACE_SEPARATOR) {
                flush(cur, words);
            } else if (isPunctuation(c)) {
                flush(cur, words);
                words.add(new String(Character.toChars(c)));
            } else {
                cur.appendCodePoint(c);
            }
        });
        flush(cur, words);
        return words;
    }

    private static void flush(StringBuilder cur, List<String> words) {
        if (!cur.isEmpty()) {
            words.add(cur.toString());
            cur.setLength(0);
        }
    }

    private static boolean isPunctuation(int c) {
        if ((c >= 33 && c <= 47) || (c >= 58 && c <= 64) || (c >= 91 && c <= 96) || (c >= 123 && c <= 126)) return true;
        return switch (Character.getType(c)) {
            case Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
                 Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
                 Character.OTHER_PUNCTUATION -> true;
            default -> false;
        };
    }

    // ---- WordPiece: greedy longest match, the whole word as [UNK] if any piece is missing

    private void wordPiece(String word, List<Integer> out) {
        int[] cps = word.codePoints().toArray();
        if (cps.length > maxCharsPerWord) {
            out.add(unk);
            return;
        }
        var pieces = new ArrayList<Integer>();
        int start = 0;
        while (start < cps.length) {
            int end = cps.length;
            Integer found = null;
            while (start < end) {
                String sub = new String(cps, start, end - start);
                if (start > 0) sub = prefix + sub;
                found = vocab.get(sub);
                if (found != null) break;
                end--;
            }
            if (found == null) {
                out.add(unk);
                return;
            }
            pieces.add(found);
            start = end;
        }
        out.addAll(pieces);
    }
}
