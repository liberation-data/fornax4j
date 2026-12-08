package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SizesTest {
    /** The Hub's download sizes, as they were said before {@link Sizes} took them over. */
    @Test
    void bytesAreSaidInPowersOfOneThousand() {
        assertEquals("0 B", Sizes.bytes(0));
        assertEquals("999 B", Sizes.bytes(999));
        assertEquals("1.0 KB", Sizes.bytes(1_000));
        assertEquals("12 KB", Sizes.bytes(12_345));
        assertEquals("512 MB", Sizes.bytes(512_000_000L));
        assertEquals("1.4 GB", Sizes.bytes(1_400_000_000L));
        assertEquals("70 GB", Sizes.bytes(69_516_578_816L));
        assertEquals("1000 TB", Sizes.bytes(1_000_000_000_000_000L));
    }
}
