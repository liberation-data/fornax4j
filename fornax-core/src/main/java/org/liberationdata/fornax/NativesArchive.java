package org.liberationdata.fornax;

import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.MemoryLimitException;
import org.tukaani.xz.XZ;
import org.tukaani.xz.XZInputStream;
import org.tukaani.xz.XZOutputStream;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A natives jar's engine libraries as one solid {@code natives.tar.xz}, and the {@code natives.sha256} beside it that
 * says what the archive must hold (#794). The engines' libraries repeat much of each other (each GPU build carries its
 * own copy of ggml and its shaders), so one xz stream over all of them, with a dictionary larger than a library, finds
 * those repeats: 0.3.14's Linux Vulkan jar went from 131 MB to 29 MB.
 *
 * <p>The build packs with {@link #pack} (run by build.gradle as {@code main}), and {@link BundledNatives} unpacks with
 * {@link #unpack}. Both sides are here so the format has one owner.
 *
 * <p>{@code natives.sha256} has a line per library, sorted by name: {@code <sha256 hex> <size> <name>}. The archive is
 * a plain ustar stream of exactly those files, in the same order, with nothing else in it.
 *
 * <p>The archive is input, though from a jar the user chose: a crafted one could otherwise write outside the cache, put
 * a link where a library should be, or fill the disk. So unpacking takes only regular files whose plain names
 * ({@link #NAME}) and sizes the list gives, checks each file's SHA-256 as it is written, and fails on anything else, a
 * truncated stream included, before the caller moves the folder into place.
 */
final class NativesArchive {
    static final String ARCHIVE = "natives.tar.xz";
    static final String LIST = "natives.sha256";

    /**
     * A library's name: no folder, no "." or "..", nothing a file system reads as a path or a device: not a trailing
     * dot, which Windows drops, nor one of Windows' device names (CON, PRN, AUX, NUL, COM1-9, LPT1-9), with or without
     * an extension, in any case.
     */
    static final Pattern NAME = Pattern.compile(
            "(?i)(?!(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\.|$))[A-Za-z0-9_+-][A-Za-z0-9._+-]{0,99}(?<!\\.)");

    /**
     * The largest library taken, and the most in all. 0.3.14's largest is 140 MB and its Linux set 403 MB, so these
     * leave room for CUDA's fat binaries while still stopping an archive that would fill the disk.
     */
    static final long MAX_FILE = 4L << 30, MAX_TOTAL = 16L << 30;
    static final int MAX_FILES = 256;

    /**
     * The dictionary {@link #pack} uses: larger than a library, so each library's copy of ggml and its shaders is found
     * in the one before. 0.3.14's largest is 100 MB: measured on its Linux libraries with xz -9e, 64 MiB gave 32.3 MB
     * and 128 MiB 28.3 MB. Unpacking takes about as much memory as the dictionary, once per version.
     */
    static final int DICTIONARY = 128 << 20;

    /** The most memory the decoder may take, in KiB: the dictionary and its buffers, with room for a larger one. */
    static final int DECODER_LIMIT_KIB = 256 << 10;

    private static final int BLOCK = 512;

    private NativesArchive() {}

    /** One library as the list names it. */
    record Entry(String name, long size, String sha256) {}

    /**
     * {@code java NativesArchive <library dir> <extension> <out dir>}: packs the {@code *.<extension>} files of the
     * library dir into {@code <out dir>/natives.tar.xz} and {@code natives.sha256}. Run by build.gradle's natives jars.
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("usage: NativesArchive <library dir> <extension> <out dir>");
        Path dir = Path.of(args[0]), out = Path.of(args[2]);
        String suffix = "." + args[1];
        List<Path> libraries;
        try (Stream<Path> files = Files.list(dir)) {
            libraries = files.filter(f -> f.getFileName().toString().endsWith(suffix) && Files.isRegularFile(f)).toList();
        }
        if (libraries.isEmpty()) throw new IOException("no *" + suffix + " in " + dir);
        Files.createDirectories(out);
        pack(libraries, out.resolve(ARCHIVE), out.resolve(LIST));
    }

    /**
     * Writes {@code libraries} to {@code archive} as one ustar stream in one xz block, and their list to {@code list}.
     * The same files give the same bytes: sorted by name, every header's time, owner and mode fixed, and the encoder
     * single-threaded with fixed settings (xz -9e's: preset 9, nice length 273, depth 512).
     */
    static void pack(List<Path> libraries, Path archive, Path list) throws IOException {
        TreeMap<String, Path> sorted = new TreeMap<>();
        for (Path p : libraries) {
            String name = p.getFileName().toString();
            if (!NAME.matcher(name).matches()) throw new IOException("a library name a natives jar can't hold: " + name);
            if (sorted.put(name, p) != null) throw new IOException("two libraries named " + name);
        }
        long tarSize = 2 * BLOCK;
        for (Path p : sorted.values()) tarSize += BLOCK + (Files.size(p) + BLOCK - 1) / BLOCK * BLOCK;
        LZMA2Options options = new LZMA2Options(9);
        options.setNiceLen(LZMA2Options.NICE_LEN_MAX);
        options.setDepthLimit(512);
        // no larger than what it compresses, as xz itself does: more buys nothing, and the encoder takes ten times it
        options.setDictSize((int) Math.max(LZMA2Options.DICT_SIZE_MIN, Math.min(DICTIONARY, tarSize)));
        StringBuilder lines = new StringBuilder();
        try (OutputStream file = Files.newOutputStream(archive);
             OutputStream xz = new XZOutputStream(new java.io.BufferedOutputStream(file, 1 << 20), options, XZ.CHECK_CRC64)) {
            byte[] buf = new byte[1 << 20];
            for (var e : sorted.entrySet()) {
                long size = Files.size(e.getValue());
                if (size > MAX_FILE) throw new IOException(e.getKey() + " is " + size + " bytes, over the " + MAX_FILE + " a natives jar may hold");
                xz.write(header(e.getKey(), size));
                MessageDigest sha = sha256();
                long written = 0;
                try (InputStream in = Files.newInputStream(e.getValue())) {
                    for (int n; (n = in.read(buf)) > 0; written += n) {
                        sha.update(buf, 0, n);
                        xz.write(buf, 0, n);
                    }
                }
                if (written != size) throw new IOException(e.getKey() + " changed while it was packed");
                xz.write(new byte[(int) ((BLOCK - size % BLOCK) % BLOCK)]);
                lines.append(HexFormat.of().formatHex(sha.digest())).append(' ').append(size).append(' ').append(e.getKey()).append('\n');
            }
            xz.write(new byte[2 * BLOCK]);   // the end of the archive
        }
        Files.writeString(list, lines, StandardCharsets.UTF_8);
    }

    /** A ustar header for a regular file: mode 0644, owner 0, time 0, so the archive depends on the bytes alone. */
    static byte[] header(String name, long size) {
        byte[] h = new byte[BLOCK];
        put(h, 0, name);
        put(h, 100, "0000644\0");
        put(h, 108, "0000000\0");
        put(h, 116, "0000000\0");
        put(h, 124, String.format("%011o\0", size));
        put(h, 136, "00000000000\0");
        h[156] = '0';
        put(h, 257, "ustar\0");
        put(h, 263, "00");
        Arrays.fill(h, 148, 156, (byte) ' ');
        long sum = 0;
        for (byte b : h) sum += b & 0xff;
        put(h, 148, String.format("%06o\0 ", sum));
        return h;
    }

    private static void put(byte[] h, int at, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, h, at, b.length);
    }

    /**
     * Reads a {@code natives.sha256}: the libraries in it, in order. Fails on a line that isn't one, a name that isn't
     * plain ({@link #NAME}), the same name twice, or sizes past {@link #MAX_FILE} or {@link #MAX_TOTAL}.
     */
    static Map<String, Entry> list(String text) throws IOException {
        Map<String, Entry> entries = new LinkedHashMap<>();
        long total = 0;
        for (String line : text.split("\n")) {
            if (line.isEmpty()) continue;
            String[] f = line.split(" ", -1);
            if (f.length != 3 || !f[0].matches("[0-9a-f]{64}") || !f[1].matches("[0-9]{1,15}"))
                throw new IOException(LIST + " has a line that isn't '<sha256> <size> <name>': " + printable(line));
            if (!NAME.matcher(f[2]).matches()) throw new IOException(LIST + " names a file that isn't a plain library name: " + printable(f[2]));
            long size = Long.parseLong(f[1]);
            if (size > MAX_FILE) throw new IOException(LIST + " gives " + f[2] + " " + size + " bytes, over the " + MAX_FILE + " allowed");
            total += size;
            if (total > MAX_TOTAL) throw new IOException(LIST + " lists over " + MAX_TOTAL + " bytes in all");
            if (entries.put(f[2], new Entry(f[2], size, f[0])) != null) throw new IOException(LIST + " lists " + f[2] + " twice");
            if (entries.size() > MAX_FILES) throw new IOException(LIST + " lists over " + MAX_FILES + " files");
        }
        if (entries.isEmpty()) throw new IOException(LIST + " lists no libraries");
        return entries;
    }

    /**
     * Unpacks {@code archive} into the empty folder {@code into}, which must hold every library {@code expected} lists
     * and nothing else, each of its size and SHA-256. On failure, what was written stays for the caller to delete: the
     * folder is never one a later run uses, as only the caller's move after this returns makes it so.
     *
     * @throws IOException naming what was wrong with the archive
     */
    static void unpack(InputStream archive, Map<String, Entry> expected, Path into) throws IOException {
        try (InputStream in = new XZInputStream(new BufferedInputStream(archive, 1 << 16), DECODER_LIMIT_KIB)) {
            unpackTar(in, expected, into);
        } catch (MemoryLimitException e) {
            throw new IOException(ARCHIVE + " needs " + e.getMemoryNeeded() + " KiB to decode, over the " + DECODER_LIMIT_KIB + " allowed", e);
        } catch (EOFException e) {
            throw new IOException(ARCHIVE + " is truncated" + (e.getMessage() != null ? ": " + e.getMessage() : ""), e);
        } catch (org.tukaani.xz.XZIOException e) {
            throw new IOException(ARCHIVE + " is not a whole xz stream: " + e.getMessage(), e);
        }
    }

    /** The ustar side of {@link #unpack}: {@code in} is the decompressed stream. */
    static void unpackTar(InputStream in, Map<String, Entry> expected, Path into) throws IOException {
        var remaining = new LinkedHashMap<>(expected);
        byte[] h = new byte[BLOCK], buf = new byte[1 << 20];
        while (true) {
            readFully(in, h, "a header");
            if (zero(h)) break;
            String name = header(h);
            Entry e = remaining.remove(name);
            if (e == null) throw new IOException(ARCHIVE + " holds " + printable(name) + (expected.containsKey(name) ? " twice" : ", which " + LIST + " doesn't list"));
            long size = octal(h, 124, 12, "size");
            if (size != e.size()) throw new IOException(ARCHIVE + " gives " + name + " " + size + " bytes, but " + LIST + " " + e.size());
            MessageDigest sha = sha256();
            try (OutputStream out = create(into.resolve(name))) {
                for (long left = size; left > 0; ) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) throw new EOFException(name + " ends early");
                    sha.update(buf, 0, n);
                    out.write(buf, 0, n);
                    left -= n;
                }
            }
            String got = HexFormat.of().formatHex(sha.digest());
            if (!got.equals(e.sha256())) throw new IOException(name + " in " + ARCHIVE + " has SHA-256 " + got + ", but " + LIST + " says " + e.sha256());
            in.skipNBytes((BLOCK - size % BLOCK) % BLOCK);
        }
        if (!remaining.isEmpty()) throw new IOException(ARCHIVE + " is missing " + remaining.keySet() + ", which " + LIST + " lists");
        // the rest must be the archive's zero padding, read to the end so xz checks the stream's integrity check
        for (int n; (n = in.read(buf)) > 0; )
            for (int i = 0; i < n; i++) if (buf[i] != 0) throw new IOException(ARCHIVE + " has data after its end");
    }

    /**
     * A new file only this user may read or write (0600 where the file system has POSIX permissions), whatever the umask:
     * {@link BundledNatives} takes a library others could write to for one that may have been changed, and unpacks again.
     */
    static OutputStream create(Path file) throws IOException {
        var options = java.util.Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        var channel = file.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? Files.newByteChannel(file, options, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.newByteChannel(file, options);
        return java.nio.channels.Channels.newOutputStream(channel);
    }

    /** The file name in header {@code h}, once it is checked to be a plain regular file a natives jar may hold. */
    private static String header(byte[] h) throws IOException {
        long sum = 0;
        for (int i = 0; i < BLOCK; i++) sum += i >= 148 && i < 156 ? ' ' : h[i] & 0xff;
        if (octal(h, 148, 8, "checksum") != sum) throw new IOException(ARCHIVE + " has a damaged header (its checksum doesn't match)");
        if (!(new String(h, 257, 5, StandardCharsets.US_ASCII).equals("ustar"))) throw new IOException(ARCHIVE + " is not a ustar archive");
        String name = string(h, 0, 100);
        if (!string(h, 345, 155).isEmpty()) throw new IOException(ARCHIVE + " holds a file in a folder: " + printable(string(h, 345, 155) + "/" + name));
        byte type = h[156];
        if (type != '0' && type != 0) throw new IOException(ARCHIVE + " holds " + printable(name) + " as " + kind(type) + "; it may hold only regular files");
        if (!NAME.matcher(name).matches()) throw new IOException(ARCHIVE + " holds a file whose name isn't a plain library name: " + printable(name));
        return name;
    }

    private static String kind(byte type) {
        return switch (type) {
            case '1' -> "a hard link";
            case '2' -> "a symbolic link";
            case '3', '4' -> "a device";
            case '5' -> "a folder";
            case '6' -> "a FIFO";
            case 'x', 'g' -> "a pax header";
            case 'L', 'K' -> "a GNU long name";
            default -> "an entry of type '" + printable(String.valueOf((char) (type & 0xff))) + "'";
        };
    }

    private static long octal(byte[] h, int at, int len, String what) throws IOException {
        String s = string(h, at, len).trim();
        if (!s.matches("[0-7]{1,12}")) throw new IOException(ARCHIVE + " has a header whose " + what + " isn't an octal number");
        return Long.parseLong(s, 8);
    }

    private static String string(byte[] h, int at, int len) {
        int end = at;
        while (end < at + len && h[end] != 0) end++;
        return new String(h, at, end - at, StandardCharsets.ISO_8859_1);
    }

    private static boolean zero(byte[] h) {
        for (byte b : h) if (b != 0) return false;
        return true;
    }

    private static void readFully(InputStream in, byte[] b, String what) throws IOException {
        int n = in.readNBytes(b, 0, b.length);
        if (n < b.length) throw new EOFException(ARCHIVE + " ends in " + what);
    }

    /** A name from the archive, quoted with anything unprintable escaped, for a message. */
    static String printable(String s) {
        StringBuilder b = new StringBuilder("'");
        for (char c : s.toCharArray()) b.append(c >= 0x20 && c < 0x7f ? String.valueOf(c) : String.format("\\u%04x", (int) c));
        return b.append('\'').toString();
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JDK has SHA-256", e);
        }
    }
}
