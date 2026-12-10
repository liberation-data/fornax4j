package org.liberationdata.fornax.hub;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Holds the file lock on one path in a JVM of its own, as a pull in another process does, until its stdin closes;
 * prints "held" once it has it. Args: lock path.
 */
final class LockHolder {
    public static void main(String[] args) throws Exception {
        Path path = Path.of(args[0]);
        Files.createDirectories(path.getParent());
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock l = ch.lock();
            System.out.println("held");
            System.out.flush();
            while (System.in.read() >= 0) { /* until the test closes stdin */ }
            l.release();
        }
    }

    private LockHolder() {}
}
