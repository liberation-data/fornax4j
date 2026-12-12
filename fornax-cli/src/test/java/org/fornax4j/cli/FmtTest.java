package org.fornax4j.cli;

import org.junit.jupiter.api.Test;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.PullProgress;

import static org.junit.jupiter.api.Assertions.*;

class FmtTest {
    @Test
    void whatATerminalWouldActOnIsNotPrinted() {
        assertEquals("a?[2Jb", Fmt.name("a\u001b[2Jb"));
        assertEquals("a?b?c", Fmt.name("a\nb\rc"));
        for (char c : new char[]{0, 8, 0x7f, 0x85, 0x9b, 0x61c, 0x200e, 0x202e, 0x2028, 0x2069})
            assertEquals("a?b", Fmt.name("a" + c + "b"), "U+" + Integer.toHexString(c));
        assertEquals("Größe 模型 \ud83d\ude42.gguf", Fmt.name("Größe 模型 \ud83d\ude42.gguf"));
        assertEquals("a?[2J\n\tb", Fmt.message("a\u001b[2J\n\tb"));
        assertEquals("null", Fmt.message(null));
        // a later line is indented, so none passes for a line of fornax's own; one that is already stays as it is
        assertEquals("a:\n  b\n\tc\n\nd".replace("\nd", "\n  d"), Fmt.message("a:\n  b\n\tc\n\nd"));
        assertEquals("a\n  fornax: done\n   x\n", Fmt.message("a\nfornax: done\n x\n"));
    }

    @Test
    void onlyANameNoShellReadsIsShownInACommand() {
        for (String s : new String[]{"tiny-Q8_0.gguf", "sub/dir/Tiny+1.0@2.gguf", ".hidden"}) assertTrue(Fmt.plain(s), s);
        for (String s : new String[]{"", "-rf", "--force", "@x", "a b", "a;b", "$(x)", "`x`", "a|b", "a&b", "a'b", "a\"b", "a\\b", "a\nb", "a%b",
                "a^b", "a*b", "~x", "a>b", "a!b", "a#b", "é", "a=b", "a,b"}) assertFalse(Fmt.plain(s), s);
    }

    @Test
    void sizesAndTimes() {
        assertEquals("270 B", Fmt.bytes(270));
        assertEquals("6 kB", Fmt.bytes(6236));
        assertEquals("639 MB", Fmt.bytes(639446688));
        assertEquals("2.5 GB", Fmt.bytes(2_497_280_000L));
        assertEquals("12.5 GB", Fmt.bytes(12_500_000_000L));
        assertEquals("4.3s", Fmt.seconds(4.33));
        assertEquals("2:05", Fmt.seconds(125));
        assertEquals("1:00:01", Fmt.seconds(3601));
    }

    @Test
    void progressLine() {
        var set = ModelCatalog.require("flux2-klein");
        var part = set.parts().get(1);
        // the part's bytes and the rate; the time left is for the whole pull (here 1.5 GB more at 10 MB/s)
        var p = new PullProgress(set, part, 1, 3, PullProgress.Phase.DOWNLOADING, 500_000_000, 1_000_000_000,
                1_500_000_000, 3_000_000_000L, 10_000_000);
        assertEquals("  [2/3] flux2-vae.safetensors   50%  500 MB / 1.0 GB  10.0 MB/s  2:30 left", PullLine.line(p, false));
        assertEquals("  [2/3] flux2-vae.safetensors   50%  500 MB / 1.0 GB  10.0 MB/s", PullLine.line(p, true));

        // where links fail: the copy's bytes, said to be a copy, with no download rate or time left
        var copying = new PullProgress(set, part, 1, 3, PullProgress.Phase.COPYING, 500_000_000, 1_000_000_000,
                3_000_000_000L, 3_000_000_000L, 10_000_000);
        assertEquals("  [2/3] flux2-vae.safetensors   50%  500 MB / 1.0 GB  copying into the cache", PullLine.line(copying, false));
    }
}
