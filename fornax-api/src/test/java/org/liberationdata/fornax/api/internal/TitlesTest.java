package org.liberationdata.fornax.api.internal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TitlesTest {

    @Test
    void aNameToShowIsKeptTrimmed() {
        assertEquals("BGE M3", Titles.fit("  BGE M3\n"));
        assertEquals("Qwen3 Ébauche 日本", Titles.fit("Qwen3 Ébauche 日本"));
        assertEquals("x".repeat(Titles.MAX), Titles.fit(" " + "x".repeat(Titles.MAX) + " "), "trimmed, then measured");
    }

    /** None, so the model is shown by its id: a name that isn't one, or isn't one to show people. */
    @Test
    void aNameNotFitToShowIsNone() {
        assertNull(Titles.fit(null));
        assertNull(Titles.fit(""));
        assertNull(Titles.fit(" \t\n"));
        assertNull(Titles.fit("x".repeat(Titles.MAX + 1)));
        assertNull(Titles.fit("BGE\u001b]0;x\u0007"), "a terminal escape");
        assertNull(Titles.fit("BGE\nM3"), "a line break inside it");
        assertNull(Titles.fit("BGE\u0085M3"), "a C1 control (next line)");
        assertNull(Titles.fit("BGE\u202eM3"), "a right-to-left override, which flips how the rest shows");
        assertNull(Titles.fit("BGE\u200bM3"), "a zero-width space, which hides itself");
        assertNull(Titles.fit("BGE M3"), "a line separator");
        assertNull(Titles.fit("BGE M3"), "a paragraph separator");
    }
}
