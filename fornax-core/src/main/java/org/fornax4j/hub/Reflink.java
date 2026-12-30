package org.fornax4j.hub;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * A copy of a file that shares the source's blocks until either is written, where the file system makes one: a reflink
 * ({@code ioctl(FICLONE)} on Linux: Btrfs, XFS, bcachefs) or a clone ({@code clonefile(2)} on macOS: APFS). It takes no
 * room and no time however big the file, and unlike a hard link it is a file of its own: its own inode, owner and
 * permissions, so changing, moving or deleting the source (a file in an app's bundle, read-only or signed) never changes
 * it. Where there is none (another file system, another volume, Windows) {@link #cloneFile} says so, and the caller
 * copies.
 */
final class Reflink {
    private Reflink() {}

    private static final String OS = System.getProperty("os.name", "");

    /**
     * Makes {@code to}, which must not exist, a reflink or clone of {@code from}: true when it did; false, with no
     * {@code to} left, where the file system or the OS can't (or the C library can't be called), for the caller to copy
     * instead. Never throws.
     */
    static boolean cloneFile(Path from, Path to) {
        try {
            if (OS.equals("Linux")) return linux(from, to);
            if (OS.startsWith("Mac")) return mac(from, to);
            return false;
        } catch (Throwable t) {   // no native access, no such call: copied instead
            try { Files.deleteIfExists(to); } catch (Exception ignored) { /* nothing made */ }
            return false;
        }
    }

    // Linux's generic values, the same on x86-64 and arm64
    private static final int O_RDONLY = 0, O_WRONLY = 1, O_CREAT = 0100, O_EXCL = 0200, O_CLOEXEC = 02000000;
    /** {@code _IOW(0x94, 9, int)}. */
    private static final long FICLONE = 0x40049409L;

    private static boolean linux(Path from, Path to) throws Throwable {
        Linker linker = Linker.nativeLinker();
        var lookup = linker.defaultLookup();
        MethodHandle open = linker.downcallHandle(lookup.find("open").orElseThrow(),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT), Linker.Option.firstVariadicArg(2));
        MethodHandle ioctl = linker.downcallHandle(lookup.find("ioctl").orElseThrow(),
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_INT), Linker.Option.firstVariadicArg(2));
        MethodHandle close = linker.downcallHandle(lookup.find("close").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT));
        try (Arena arena = Arena.ofConfined()) {
            int src = (int) open.invokeExact(arena.allocateFrom(from.toString()), O_RDONLY | O_CLOEXEC, 0);
            if (src < 0) return false;
            int dst = -1;
            boolean cloned = false;
            try {
                dst = (int) open.invokeExact(arena.allocateFrom(to.toString()), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0644);
                if (dst < 0) return false;
                cloned = (int) ioctl.invokeExact(dst, FICLONE, src) == 0;
            } finally {
                if (dst >= 0) closed((int) close.invokeExact(dst));
                closed((int) close.invokeExact(src));
                if (dst >= 0 && !cloned) Files.deleteIfExists(to);
            }
            return cloned;
        }
    }

    /** What close(2) gave, unread: a descriptor only read from, or one whose file is checked after, has nothing to say. */
    private static void closed(int result) {}

    private static boolean mac(Path from, Path to) throws Throwable {
        Linker linker = Linker.nativeLinker();
        MethodHandle clonefile = linker.downcallHandle(linker.defaultLookup().find("clonefile").orElseThrow(),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocateFrom(from.toString()), dst = arena.allocateFrom(to.toString());
            return (int) clonefile.invokeExact(src, dst, 0) == 0;   // makes nothing where it fails
        }
    }
}
