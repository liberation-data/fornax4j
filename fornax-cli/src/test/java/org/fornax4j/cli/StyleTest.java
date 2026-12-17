package org.fornax4j.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StyleTest {

    private static final Style TERMINAL = Style.of(true, Map.of(), false, StandardCharsets.UTF_8);
    private static final Style ASCII = Style.of(true, Map.of(), false, StandardCharsets.US_ASCII);

    @Test
    void plainUnlessATerminalThatWantsColour() {
        assertSame(Style.PLAIN, Style.of(false, Map.of(), false, StandardCharsets.UTF_8), "piped");
        assertSame(Style.PLAIN, Style.of(true, Map.of("NO_COLOR", "1"), false, StandardCharsets.UTF_8));
        assertSame(Style.PLAIN, Style.of(true, Map.of(), true, StandardCharsets.UTF_8), "--no-color");
        assertSame(Style.PLAIN, Style.of(true, Map.of("TERM", "dumb"), false, StandardCharsets.UTF_8));
        // NO_COLOR set but empty is not set, as no-color.org has it
        assertEquals(true, Style.of(true, Map.of("NO_COLOR", ""), false, StandardCharsets.UTF_8).on());
    }

    @Test
    void onWindowsOnlyATerminalThatTakesEscapesGetsColour() {
        assertSame(Style.PLAIN, Style.of(true, Map.of(), false, StandardCharsets.UTF_8, true), "the older console");
        assertEquals(true, Style.of(true, Map.of("WT_SESSION", "x"), false, StandardCharsets.UTF_8, true).on());
        assertEquals(true, Style.of(true, Map.of("TERM", "xterm-256color"), false, StandardCharsets.UTF_8, true).on());
    }

    @Test
    void plainLeavesEveryLineAsItIs() {
        String refusal = "fornax pull: x can't run here\n  why\n→ fornax pull x:q8_0";
        assertEquals(refusal, Style.PLAIN.refusal(refusal));
        assertEquals(refusal, Style.PLAIN.commands(refusal));
        assertEquals("[fornax] saved a.mp4", Style.PLAIN.done("[fornax] saved a.mp4"));
        assertEquals("[fornax] x may not fit", Style.PLAIN.warning("[fornax] x may not fit"));
        assertEquals("fornax chat q", Style.PLAIN.command("fornax chat q"));
    }

    @Test
    void aTerminalGetsSymbolsInColour() {
        assertEquals("\033[32m✓\033[0m [fornax] saved a.mp4", TERMINAL.done("[fornax] saved a.mp4"));
        assertEquals("\033[33m⚠\033[0m [fornax] x may not fit", TERMINAL.warning("[fornax] x may not fit"));
        assertEquals("\033[1mfornax chat q\033[0m", TERMINAL.command("fornax chat q"));
    }

    @Test
    void aRefusalIsMarkedAndItsCommandsBoldIndentedOrNot() {
        assertEquals("\033[31m✗\033[0m fornax pull: x can't run here\n  why\n→ \033[1mfornax pull x:q8_0\033[0m\n"
                        + "  → \033[1mfornax pull x:q6_k\033[0m",
                TERMINAL.refusal("fornax pull: x can't run here\n  why\n→ fornax pull x:q8_0\n  → fornax pull x:q6_k"));
    }

    @Test
    void aTerminalNotInUtf8GetsAscii() {
        assertEquals("\033[32mok\033[0m done", ASCII.done("done"));
        assertEquals("\033[33m!\033[0m careful", ASCII.warning("careful"));
        assertEquals("\033[31mx\033[0m no\n-> \033[1mfornax pull y\033[0m", ASCII.refusal("no\n→ fornax pull y"));
    }

    /** A fine-tune's variant list (#931): its marks, the dimmed size, and the pull's first and last lines. */
    @Test
    void aVariantListsMarksSizesAndThePullsOwnLines() {
        assertEquals("\033[32m✓\033[0m \033[33m⚠\033[0m \033[31m✗\033[0m",
                String.join(" ", TERMINAL.fitsMark(), TERMINAL.tightMark(), TERMINAL.noMark()));
        assertEquals("\033[32m+\033[0m \033[33m!\033[0m \033[31mx\033[0m", String.join(" ", ASCII.fitsMark(), ASCII.tightMark(), ASCII.noMark()));
        assertEquals("  ! x", String.join(" ", Style.PLAIN.fitsMark(), Style.PLAIN.tightMark(), Style.PLAIN.noMark()));
        assertEquals("\033[2m8.9 GB\033[0m", TERMINAL.dim("8.9 GB"));
        assertEquals("8.9 GB", Style.PLAIN.dim("8.9 GB"));
        assertEquals("🔥 x is ready", TERMINAL.fire("x is ready"));
        assertEquals("x is ready", ASCII.fire("x is ready"));
        assertEquals("x is ready", Style.PLAIN.fire("x is ready"));
    }

    @Test
    void aCommandWithDollarsOrBackslashesIsKeptAsItIs() {
        assertEquals("→ \033[1mfornax chat \"a $1 \\\\ b\"\033[0m", TERMINAL.commands("→ fornax chat \"a $1 \\\\ b\""));
    }
}
