package org.fornax4j.api.internal;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A language's code ({@code en}) and its name in a Fornax4j Server's {@code verbose_json} ({@code english}), both
 * ways: the server names the language whisper detected, its client turns the name back into a code, and an in-process
 * transcription goes through both, so a {@code Transcription} says the same in-process as on a server. One table, so
 * the three can't drift apart.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class Languages {
    private Languages() {}

    /** Whisper's names where Java's differ ("bangla", "māori", "burmese"), or Java has none (whisper's own "jw"). */
    private static final Map<String, String> WHISPER_NAMES = Map.of(
            "bn", "bengali", "jw", "javanese", "mi", "maori", "my", "myanmar", "nn", "nynorsk");

    /** Each name {@link #name} gives (and Java's for every other ISO language), to its code. */
    private static final Map<String, String> CODES = codes();

    private static Map<String, String> codes() {
        Map<String, String> codes = new LinkedHashMap<>();
        for (String c : Locale.getISOLanguages())   // getLanguage(): the current code for an old one Java lists too (ji, iw, in)
            codes.putIfAbsent(Locale.of(c).getDisplayLanguage(Locale.ENGLISH).toLowerCase(Locale.ROOT),
                    Locale.of(c).getLanguage());
        WHISPER_NAMES.forEach((code, name) -> codes.put(name, code));
        codes.putAll(Map.of("hawaiian", "haw", "cantonese", "yue"));   // whisper's three-letter codes, which Java's list lacks
        return Map.copyOf(codes);
    }

    /**
     * A language's English name in lower case, as OpenAI's verbose_json has it ("english" for "en"); the code itself
     * when Java doesn't know it, and null for null. Where Java's name isn't whisper's, whisper's wins.
     */
    public static String name(String code) {
        if (code == null) return null;
        String whisper = WHISPER_NAMES.get(code);
        if (whisper != null) return whisper;
        String name = Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH);
        return name.isEmpty() || name.equalsIgnoreCase(code) ? code : name.toLowerCase(Locale.ROOT);
    }

    /**
     * The code ({@code en}) for a language's name as {@link #name} gives it ({@code english}), in any case; a name it
     * doesn't know (or a code) as it is, and null for null.
     */
    public static String code(String name) {
        if (name == null) return null;
        String code = CODES.get(name.toLowerCase(Locale.ROOT));
        return code != null ? code : name;
    }
}
