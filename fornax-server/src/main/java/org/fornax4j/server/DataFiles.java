package org.fornax4j.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The JSON files a server keeps in its data directory ({@link FornaxServer.Builder#dataDir}): the pins
 * ({@link SavedPins}) and the models downloaded by reference ({@link SavedRequested}). Each is read with a cap, so a
 * huge one is refused rather than read whole, and written whole and at once, so that the next start finds the old file
 * or the new, never half of one.
 */
final class DataFiles {
    /** The most of a file read: far more than any of these takes. */
    static final int MAX_BYTES = 1 << 20;

    /**
     * How many times a rename over a file is tried ({@link #replace}), and the pause before the second try, doubled
     * before each later one: 20 + 40 + 80 + 160 ms, about a third of a second in all. On Windows a reader that opened
     * the file without {@code FILE_SHARE_DELETE} (Python's {@code open}, .NET's {@code File.ReadAllText}) makes the
     * rename fail with a sharing violation (an {@link java.nio.file.AccessDeniedException}) until it closes the file,
     * which takes it a moment; failing the write for that would leave clients a stale file, or none.
     */
    static final int MOVE_TRIES = 5;
    static final Duration MOVE_PAUSE = Duration.ofMillis(20);

    /** A rename of one file over another: {@link Files#move}, or a test's stand-in. */
    @FunctionalInterface
    interface Mover { void move(Path from, Path to) throws IOException; }

    /** A pause between tries: {@link Thread#sleep}, or a test's stand-in that records it. */
    @FunctionalInterface
    interface Pause { void sleep(Duration d) throws InterruptedException; }

    private DataFiles() {}

    /**
     * The JSON a file holds, parsed.
     *
     * @param what what the file is, for a refusal: "a pins file"
     * @throws NoSuchFileException      for no file, a folder on its path that is a file included: JDK 22 reports that
     *                                  (ENOTDIR) as a plain {@link FileSystemException}, JDK 25 as no file, and a
     *                                  caller is told the same on each
     * @throws IllegalArgumentException for one over {@link #MAX_BYTES}, one that isn't JSON, or one that isn't a regular
     *                                  file: a FIFO no one writes would hold the open, and the start, for ever
     */
    static Object read(Path file, String what) throws IOException {
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class);
        } catch (NoSuchFileException e) {
            throw e;
        } catch (FileSystemException e) {
            Path parent = file.toAbsolutePath().getParent();
            if (parent == null || Files.isDirectory(parent)) throw e;
            NoSuchFileException none = new NoSuchFileException(file.toString(), null, e.getReason());
            none.initCause(e);
            throw none;
        }
        if (!attrs.isRegularFile())
            throw new IllegalArgumentException("it " + ApiKeys.NOT_REGULAR);
        byte[] content;
        try (InputStream in = Files.newInputStream(file)) { content = in.readNBytes(MAX_BYTES + 1); }
        if (content.length > MAX_BYTES) throw new IllegalArgumentException("it is over 1 MiB, too big to be " + what);
        return org.fornax4j.Json.parse(new String(content, StandardCharsets.UTF_8));
    }

    /**
     * Writes the JSON to the file at once: a temporary file beside it, flushed to disk, renamed over it, and the
     * directory flushed. Atomic where the platform renames atomically; where it doesn't, a plain replace. The directory
     * is made if need be; the temporary file is gone afterwards, whether or not the write worked.
     */
    static void write(Path file, Object json) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "." + file.getFileName() + ".", ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                put(ch, json);
            }
            replace(tmp, file, dir);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * {@link #write}, for a file that holds a secret (the discovery file's token, {@link Discovery}): readable and
     * writable by its owner alone from the moment it exists, 0600 on POSIX and an ACL naming only its owner on Windows
     * (given as it is made, {@link #ownerOnlyAclAtCreation}), before anything is written to it, and written as {@code <name>.tmp} beside it, a name a reader can count on
     * never to be the file itself. The caller holds the lock that makes it the one writer, so a {@code .tmp} left by a
     * crash is its own to replace. A file system that has neither POSIX permissions nor ACLs gets no file: there is no
     * keeping the secret from other users there.
     *
     * @throws IOException as well when the file can't be made owner-only
     */
    static void writeOwnerOnly(Path file, Object json) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = dir.resolve(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        writeOwnerOnly(file, json, tmp, DataFiles::moveOver);
    }

    /**
     * {@link #writeOwnerOnly(Path, Object)}, for a file more than one process may write (the client registry, which
     * every server on the account may): its temporary file beside it has a name of its own,
     * {@code .<name>.<random>.tmp},
     * so that two writers never take each other's, and the last rename wins whole. Renamed over the file by
     * {@code mover} ({@link #moveOver}, or a test's stand-in for a crash before the rename).
     */
    static void writeOwnerOnlyOwnTemp(Path file, Object json, Mover mover) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        writeOwnerOnly(file, json, dir.resolve("." + file.getFileName() + "." + java.util.UUID.randomUUID() + ".tmp"),
                mover);
    }

    /** Writes {@code json} to {@code tmp}, owner-only from the start; {@code mover} then puts it over {@code file}. */
    private static void writeOwnerOnly(Path file, Object json, Path tmp, Mover mover) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        boolean posix = Files.getFileStore(dir).supportsFileAttributeView(PosixFileAttributeView.class);
        FileAttribute<?>[] mode = posix
                ? new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))}
                : ownerOnlyAclAtCreation(dir);
        try {
            try (FileChannel ch = FileChannel.open(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS), mode)) {
                if (!posix) ownerOnlyAcl(tmp);
                put(ch, json);
            }
            moveRetrying(tmp, file, mover, Thread::sleep);
            ApiKeys.syncDirectory(dir);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * The owner-only ACL as an attribute the file is made with, naming the user this process runs as: Windows checks
     * access as a file is opened, and a handle another user opened in the moment between the file's making and
     * {@link #ownerOnlyAcl} would keep it, to read the secret written after. {@link #ownerOnlyAcl} still follows, with
     * the owner Windows recorded, so a user name that can't be looked up here gives no attribute rather than no file.
     *
     * @throws IOException when the file system has no ACLs
     */
    private static FileAttribute<?>[] ownerOnlyAclAtCreation(Path dir) throws IOException {
        if (!Files.getFileStore(dir).supportsFileAttributeView(AclFileAttributeView.class))
            throw new IOException("can't make a file in " + dir + " readable by its owner alone: its file system has "
                    + "neither POSIX permissions nor ACLs");
        UserPrincipal me;
        try {
            me = dir.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name"));
        } catch (IOException | UnsupportedOperationException e) {
            return new FileAttribute<?>[0];
        }
        List<AclEntry> entries = List.of(ownerEntry(me));
        return new FileAttribute<?>[]{new FileAttribute<List<AclEntry>>() {
            @Override public String name() { return "acl:acl"; }
            @Override public List<AclEntry> value() { return entries; }
        }};
    }

    /** Every permission, for {@code owner} alone. */
    private static AclEntry ownerEntry(UserPrincipal owner) {
        return AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
    }

    /**
     * Gives {@code file} an ACL with one entry, its owner's, replacing what it inherited from its directory, so that no
     * one else may open it: Windows' owner-only, as 0600 is POSIX's.
     *
     * @throws IOException when the file system has no ACLs
     */
    static void ownerOnlyAcl(Path file) throws IOException {
        AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (acl == null || !Files.getFileStore(file).supportsFileAttributeView(AclFileAttributeView.class))
            throw new IOException("can't make " + file + " readable by its owner alone: its file system has neither "
                    + "POSIX permissions nor ACLs");
        acl.setAcl(List.of(ownerEntry(acl.getOwner())));
    }

    /** The JSON, with a line's end, written whole to {@code ch} and flushed to disk. */
    private static void put(FileChannel ch, Object json) throws IOException {
        ByteBuffer b = ByteBuffer.wrap((Json.write(json) + "\n").getBytes(StandardCharsets.UTF_8));
        while (b.hasRemaining()) ch.write(b);
        ch.force(true);
    }

    /**
     * Renames {@code tmp} over {@code file}, atomically where the platform can, then flushes the directory. A rename
     * that fails for a while (a reader holding the file open on Windows) is tried again ({@link #moveRetrying}).
     */
    private static void replace(Path tmp, Path file, Path dir) throws IOException {
        moveRetrying(tmp, file, DataFiles::moveOver, Thread::sleep);
        ApiKeys.syncDirectory(dir);
    }

    /** {@code from} renamed over {@code to}: atomically where the platform can, else a plain replace. */
    static void moveOver(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * {@code mover} run up to {@link #MOVE_TRIES} times, pausing {@link #MOVE_PAUSE}, then twice as long each time,
     * between tries, while it fails with a {@link FileSystemException} that may pass: a sharing violation or an access
     * denied (see {@link #MOVE_TRIES}). One that won't pass by waiting (no such file, no atomic move, a folder in the
     * way) fails at once, as does any other {@link IOException}; the last try's failure is the one thrown.
     *
     * @throws InterruptedIOException when interrupted between tries, the interrupt kept
     */
    static void moveRetrying(Path from, Path to, Mover mover, Pause pause) throws IOException {
        Duration wait = MOVE_PAUSE;
        for (int tried = 1; ; tried++) {
            try {
                mover.move(from, to);
                return;
            } catch (NoSuchFileException | AtomicMoveNotSupportedException | java.nio.file.FileAlreadyExistsException
                     | java.nio.file.DirectoryNotEmptyException | java.nio.file.NotDirectoryException e) {
                throw e;
            } catch (FileSystemException e) {
                if (tried >= MOVE_TRIES) throw e;
            }
            try { pause.sleep(wait); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted renaming " + from + " over " + to);
            }
            wait = wait.multipliedBy(2);
        }
    }

    /** An exception's reason, for a log line: its class and message. */
    static String reason(Exception e) {
        return e.getMessage() != null ? e.getClass().getSimpleName() + ": " + e.getMessage() : e.toString();
    }
}
