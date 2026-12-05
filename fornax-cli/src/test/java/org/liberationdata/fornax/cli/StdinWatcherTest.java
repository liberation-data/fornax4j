package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.liberationdata.fornax.cli.StdinWatcher.*;

/**
 * {@code fornax server --exit-on-stdin-eof}'s check of stdin, on modes of its own; the real stdin is StdinEofTest's,
 * and the watch itself fornax-core's StdinEndTest.
 */
class StdinWatcherTest {
    @Test
    void onlyAPipeOrASocketIsAllowed() {
        assertNull(refusal(false, S_IFIFO | 0600));
        assertNull(refusal(false, S_IFSOCK | 0777));   // Node's stdio pipes
        String devNull = refusal(true, S_IFCHR | 0666);
        assertTrue(devNull.contains("it is /dev/null, which ends at once"), devNull);
        String tty = refusal(false, S_IFCHR | 0620);
        assertTrue(tty.contains("it is a terminal"), tty);
        assertTrue(tty.contains("leave out --exit-on-stdin-eof"), tty);
        String file = refusal(false, 0100644);
        assertTrue(file.contains("it is a file, which ends once it has been read"), file);
    }
}
