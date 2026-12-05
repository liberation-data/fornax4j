package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.liberationdata.fornax.cli.StdinWatcher.*;

/** {@code fornax server --exit-on-stdin-eof}'s watcher, on streams of its own; the real stdin is StdinEofTest's. */
class StdinWatcherTest {
    @Test
    void closingThePipeRunsTheCallbackOnce() throws Exception {
        var in = new PipedInputStream();
        var parent = new PipedOutputStream(in);
        var closed = new AtomicInteger();
        Thread t = StdinWatcher.start(in, closed::incrementAndGet);
        assertTrue(t.isDaemon());   // it mustn't keep the JVM up
        parent.write("ignored\n".repeat(5000).getBytes());   // more than one read's worth, all discarded
        parent.flush();
        assertFalse(t.join(Duration.ofMillis(200)));   // what is written doesn't stop it
        assertEquals(0, closed.get());
        parent.close();
        assertTrue(t.join(Duration.ofSeconds(10)));
        assertEquals(1, closed.get());
    }

    @Test
    void aReadErrorCountsAsTheEnd() throws Exception {
        var closed = new AtomicInteger();
        InputStream broken = new InputStream() {
            @Override public int read() throws IOException { throw new IOException("Bad file descriptor"); }
        };
        assertTrue(StdinWatcher.start(broken, closed::incrementAndGet).join(Duration.ofSeconds(10)));
        assertEquals(1, closed.get());
    }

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
