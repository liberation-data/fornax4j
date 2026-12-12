package org.fornax4j.api.internal;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class LanguagesTest {

    @Test
    void givesTheServersLanguageNamesAsCodes() {
        assertEquals("fr", Languages.code("French"));
        assertEquals("jw", Languages.code("javanese"));   // whisper's, not Java's jv
        assertEquals("yue", Languages.code("cantonese"));
        assertEquals("yi", Languages.code("yiddish"));    // not ji, the old code Java also lists
        assertEquals("he", Languages.code("hebrew"));
        assertEquals("id", Languages.code("indonesian"));
        assertEquals("xx", Languages.code("xx"));         // a code the server didn't know a name for
        assertNull(Languages.code(null));
    }

    @Test
    void namesALanguageAsOpenAisVerboseJsonDoes() {
        assertEquals("english", Languages.name("en"));
        assertEquals("german", Languages.name("de"));
        assertEquals("bengali", Languages.name("bn"));    // whisper's, not Java's bangla
        assertEquals("javanese", Languages.name("jw"));   // whisper's own code, which Java doesn't know
        assertEquals("xx", Languages.name("xx"));
        assertNull(Languages.name(null));
    }

    /** What an in-process transcription gives: the server's name for whisper's code, read back as the client does. */
    @Test
    void everyCodeWhisperGivesComesBackFromItsName() {
        List<String> whisper = List.of("en", "zh", "de", "es", "ru", "ko", "fr", "ja", "pt", "tr", "pl", "ca", "nl", "ar",
                "sv", "it", "id", "hi", "fi", "vi", "he", "uk", "el", "ms", "cs", "ro", "da", "hu", "ta", "no", "th", "ur",
                "hr", "bg", "lt", "la", "mi", "ml", "cy", "sk", "te", "fa", "lv", "bn", "sr", "az", "sl", "kn", "et", "mk",
                "br", "eu", "is", "hy", "ne", "mn", "bs", "kk", "sq", "sw", "gl", "mr", "pa", "si", "km", "sn", "yo", "so",
                "af", "oc", "ka", "be", "tg", "sd", "gu", "am", "yi", "lo", "uz", "fo", "ht", "ps", "tk", "nn", "mt", "sa",
                "lb", "my", "bo", "tl", "mg", "as", "tt", "haw", "ln", "ha", "ba", "jw", "su", "yue");
        for (String code : whisper)
            assertEquals(code, Languages.code(Languages.name(code)), code + " as " + Languages.name(code));
        assertEquals("en", Languages.code(Languages.name("en").toUpperCase(Locale.ROOT)));
    }
}
