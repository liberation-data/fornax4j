package org.liberationdata.fornax.internal;

import java.io.IOException;
import java.io.InputStream;

/**
 * The end of a child process's stdin, as the sign that the process that started it has gone. The parent keeps a pipe
 * to the child's stdin open and writes nothing; the operating system closes that pipe when the parent ends, however it
 * ends (SIGKILL included, where the parent's own clean-up never runs), so the child doesn't outlive it.
 *
 * <p>Here, in fornax-core, because two processes stop this way: a worker ({@code WorkerMain}) and
 * {@code fornax server --exit-on-stdin-eof}, in fornax-cli.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class StdinEnd {
    private StdinEnd() {}

    /**
     * Reads {@code in} on a daemon thread named {@code threadName}, discarding what it reads, and runs {@code onEnd}
     * once, at its end. A read error counts as the end: the pipe can't carry anything from the parent any more, so
     * waiting on it would leave the process running with no way to learn that the parent has gone.
     */
    public static Thread watch(InputStream in, String threadName, Runnable onEnd) {
        return Thread.ofPlatform().daemon().name(threadName).start(() -> {
            byte[] buf = new byte[8192];
            try {
                while (in.read(buf) >= 0) {
                    // what the parent writes is ignored: only the end means something
                }
            } catch (IOException ignored) {
                // as the end, above
            }
            onEnd.run();
        });
    }
}
