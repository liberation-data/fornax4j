package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The watch on a parent's pipe, on streams of its own; a real stdin is fornax-cli's StdinEofTest and the workers'. */
class StdinEndTest {
    @Test
    void closingThePipeRunsTheCallbackOnce() throws Exception {
        var in = new PipedInputStream();
        var parent = new PipedOutputStream(in);
        var closed = new AtomicInteger();
        Thread t = StdinEnd.watch(in, "test-stdin-end", closed::incrementAndGet);
        assertTrue(t.isDaemon());   // it mustn't keep the JVM up
        assertEquals("test-stdin-end", t.getName());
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
        assertTrue(StdinEnd.watch(broken, "test-stdin-end", closed::incrementAndGet).join(Duration.ofSeconds(10)));
        assertEquals(1, closed.get());
    }
}
