package org.fornax4j.hub;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The precision a weights file's name says it is in, as a fine-tune's repo ships each part in several
 * ({@link FineTunes}): GGUF quants ({@code Q4_K_M}, {@code Q8_0}, {@code IQ4_XS}) and safetensors' precision words
 * ({@code fp8}, {@code fp8_e4m3fn}, {@code fp8_scaled}, {@code int8}, {@code bf16}, {@code fp16}, {@code nvfp4}). A variant is matched in a
 * name ignoring case, as {@link GgufFiles#match} matches a GGUF tag, but as a word of the name, not anywhere in it:
 * {@code f16} isn't in {@code bf16}, nor {@code int8} in {@code uint8}.
 */
final class Variants {
    private Variants() {}

    /** A precision word, between characters that aren't letters or digits. */
    private static final Pattern PRECISION = Pattern.compile("(?<![a-z0-9])(i?q\\d+(?:_[a-z0-9]+)*|b?f16|fp16|f32|fp32|"
            + "f8(?:_e\\d+m\\d+(?:fn)?)?(?:_scaled)?|fp8(?:_e\\d+m\\d+(?:fn)?)?(?:_scaled)?|int[48]|nvfp4|mxfp4|fp4)(?![a-z0-9])");

    /** The precision word in a path's file name, in lower case ({@code q8_0}, {@code fp8_e4m3fn}); empty for none. */
    static Optional<String> of(String path) {
        Matcher m = PRECISION.matcher(GgufFiles.name(path).toLowerCase(Locale.ROOT));
        String last = null;
        while (m.find()) last = m.group(1);   // the last: a GGUF made from an fp8 file, tune-fp8-Q8_0, is Q8_0
        return Optional.ofNullable(last);
    }

    /**
     * Whether a path's file name has {@code variant} as a word, ignoring case: {@code q8_0} in {@code Tune-Q8_0.gguf},
     * {@code fp8} in {@code tune_fp8_e4m3fn.safetensors} (an underscore ends a word, so a variant may be the start of a
     * precision), never {@code f16} in {@code bf16}.
     */
    static boolean has(String path, String variant) {
        String name = GgufFiles.name(path).toLowerCase(Locale.ROOT), v = variant.toLowerCase(Locale.ROOT);
        for (int i = name.indexOf(v); i >= 0; i = name.indexOf(v, i + 1)) {
            boolean before = i == 0 || !Character.isLetterOrDigit(name.charAt(i - 1));
            int end = i + v.length();
            if (before && (end == name.length() || !Character.isLetterOrDigit(name.charAt(end)))) return true;
        }
        return false;
    }

    /**
     * Whether naming a variant narrows {@code files}: they are in two precisions or more between them (a name with none
     * counts as one more), as a fine-tune's diffusion models at Q4_K_M, Q8_0 and two fp8 are, even where two share one.
     * Files all in one precision, such as a spatial and a temporal upscaler both bf16, no variant tells apart.
     */
    static boolean narrows(java.util.List<RepoIndex.RepoFile> files) {
        return files.stream().map(f -> of(f.path()).orElse("")).distinct().limit(2).count() > 1;
    }
}
