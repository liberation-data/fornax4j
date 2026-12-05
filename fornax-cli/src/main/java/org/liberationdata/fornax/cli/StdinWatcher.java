package org.liberationdata.fornax.cli;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@code fornax server --exit-on-stdin-eof}: the server stops when its stdin ends. An app that starts the server as a
 * child process keeps a pipe to the child's stdin open and never writes to it; the operating system closes that pipe
 * when the app ends, however it ends (SIGKILL included, where the app's own clean-up never runs), so the server doesn't
 * outlive it, holding its port and its models.
 *
 * <p>Only a pipe or a socket says that: a terminal doesn't end when the app does, {@code /dev/null} ends at once and a
 * file once it has been read. So {@link #refusal()} refuses those, as far as it can tell them apart: on Linux and macOS
 * (macOS untested), by {@code /dev/fd/0}. Where that can't be read (Windows), stdin isn't checked, and an end of stdin
 * stops the server whatever stdin is.
 */
final class StdinWatcher {
    private StdinWatcher() {}

    /** The file type bits of a POSIX mode, and the types a parent's pipe can be (Node's stdio pipes are sockets). */
    static final int S_IFMT = 0170000, S_IFIFO = 0010000, S_IFSOCK = 0140000, S_IFCHR = 0020000;

    /**
     * Reads {@code in} on a daemon thread, discarding what it reads, and runs {@code onClosed} once, at its end. A read
     * error counts as the end: the pipe can't carry anything from the parent any more, so waiting on it would leave the
     * server running with no way to learn that the parent has gone.
     */
    static Thread start(InputStream in, Runnable onClosed) {
        return Thread.ofPlatform().daemon().name("fornax-stdin-eof").start(() -> {
            byte[] buf = new byte[8192];
            try {
                while (in.read(buf) >= 0) {
                    // what the parent writes is ignored: only the end means something
                }
            } catch (IOException ignored) {
                // as the end, above
            }
            onClosed.run();
        });
    }

    /** Why this process's stdin can't tell the server its parent has gone; null when it can, or can't be checked. */
    static String refusal() {
        Path stdin = Path.of("/dev/fd/0");
        try {
            boolean devNull = Files.isSameFile(stdin, Path.of("/dev/null"));
            return refusal(devNull, (Integer) Files.getAttribute(stdin, "unix:mode"));
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            return null;   // no /dev/fd (Windows), or no unix view of it: not checked
        }
    }

    /** {@link #refusal()} from what it read: whether stdin is /dev/null, and its POSIX mode. */
    static String refusal(boolean devNull, int mode) {
        int type = mode & S_IFMT;
        if (type == S_IFIFO || type == S_IFSOCK) return null;
        String what = devNull ? "/dev/null, which ends at once"
                : type == S_IFCHR ? "a terminal (or another device), which doesn't end when that program does"
                : "a file, which ends once it has been read";
        return "--exit-on-stdin-eof needs stdin to be a pipe from the program that starts the server, and it is " + what
                + "; leave out --exit-on-stdin-eof to run the server by hand";
    }
}
