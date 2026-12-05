package org.liberationdata.fornax.sd;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What Sd's default log sink prints of a line stable-diffusion.cpp logged, which may name a file or carry text from a
 * model file a stranger made: control and bidi characters as {@code ?}, as the native shims print theirs. No natives.
 */
class EngineLogTest {

    /** What EngineLog.print writes to stderr for an error line. */
    static String printed(String text) {
        PrintStream err = System.err;
        var out = new ByteArrayOutputStream();
        System.setErr(new PrintStream(out, true, StandardCharsets.UTF_8));
        try { EngineLog.print(Sd.SD_LOG_ERROR, text); } finally { System.setErr(err); }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void anErrorLineIsPrintedWithoutWhatWouldDriveTheTerminal() {
        assertEquals("unknown tensor '?[2J?[Hname'\n", printed("unknown tensor '\u001b[2J\u001b[Hname'\n"));
        assertEquals("a?]8;;https://x.example/?b?]8;;?\\c", printed("a\u001b]8;;https://x.example/\u0007b\u001b]8;;\u001b\\c"));
        assertEquals("a?2Jb", printed("a\u009b2Jb"));
        assertEquals("model?fuggu.exe", printed("model\u202efuggu.exe"));
        for (char c : "\u061c\u200e\u200f\u2028\u2029\u202a\u202e\u2066\u2069\u007f\r\b".toCharArray())
            assertEquals("a?b", printed("a" + c + "b"), "U+" + Integer.toHexString(c));
    }

    @Test
    void textIsKeptAndSoAreTheTabAndTheFinalNewline() {
        assertEquals("Größe 模型 🙂.gguf\tok\n", printed("Größe 模型 🙂.gguf\tok\n"));
    }

    /** A message of several lines: as the CLI's Fmt.message, each later line indented unless it is already, or empty. */
    @Test
    void laterLinesAreIndentedSoNonePassesForALineOfItsOwn() {
        assertEquals("a\n  fornax: done\n", printed("a\nfornax: done\n"));
        assertEquals("a:\n  b\n", printed("a:\n  b\n"));
        assertEquals("a\n\tb\n   c", printed("a\n\tb\n c"));
        assertEquals("error: unexpected character: ;\n  ...{{ x ; }}...\n        ^\n",
                printed("error: unexpected character: ;\n...{{ x ; }}...\n        ^\n"));
        assertEquals("a?\n  b?\n", printed("a\r\nb\r\n"));
        assertEquals("a\n\n  b\n\n", printed("a\n\nb\n\n"));
        assertEquals("a\n  ?[2Jb", printed("a\n\u001b[2Jb"));
    }

    @Test
    void whatIsntValidUtf8IsAQuestionMark() {
        // The upcall's text is decoded from UTF-8, which turns a byte that isn't part of it into U+FFFD.
        assertEquals("a?b", printed("a\ufffdb"));
    }

    @Test
    void quietPrintsErrorsOnlyVerboseAddsInfoAndDebugEverything() {
        assertEquals(Sd.SD_LOG_ERROR, EngineLog.threshold(null));       // a warning isn't printed
        assertEquals(Sd.SD_LOG_INFO, EngineLog.threshold("1"));         // nor a verbose line
        assertEquals(Sd.SD_LOG_DEBUG, EngineLog.threshold("DEBUG"));
    }

    /** sd_log_level_t's order in the header native/build.sh fetched, when there is one: Sd's numbers follow it. */
    @Test
    void theLevelsAreNumberedAsStableDiffusionCppNumbersThem() throws Exception {
        Path header = Path.of(System.getProperty("user.dir")).resolveSibling("engines-src/stable-diffusion.cpp/include/stable-diffusion.h");
        assumeTrue(Files.exists(header), "stable-diffusion.cpp not fetched");
        String h = Files.readString(header);
        int start = h.indexOf("enum sd_log_level_t");
        String body = h.substring(h.indexOf('{', start) + 1, h.indexOf('}', start));
        List<String> names = java.util.Arrays.stream(body.split(",")).map(String::strip).filter(n -> !n.isEmpty()).toList();
        assertEquals(List.of("SD_LOG_DEBUG", "SD_LOG_VERBOSE", "SD_LOG_INFO", "SD_LOG_WARN", "SD_LOG_ERROR"), names);
        assertEquals(List.of(0, 1, 2, 3, 4), List.of(Sd.SD_LOG_DEBUG, Sd.SD_LOG_VERBOSE, Sd.SD_LOG_INFO, Sd.SD_LOG_WARN, Sd.SD_LOG_ERROR));
    }
}
