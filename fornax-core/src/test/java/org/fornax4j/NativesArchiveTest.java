package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The natives jar's natives.tar.xz (#794): packing it as the build does, and unpacking it as BundledNatives does. */
class NativesArchiveTest {
    @TempDir Path tmp;

    private static final String PLATFORM = BundledNatives.platform(System.getProperty("os.name"), System.getProperty("os.arch"));

    @Test
    void packsAndUnpacksTheSameBytes() throws IOException {
        Map<String, byte[]> libs = libraries();
        Path packed = pack(libs, "out");
        var expected = NativesArchive.list(Files.readString(packed.resolve(NativesArchive.LIST)));
        assertEquals(List.copyOf(new java.util.TreeSet<>(libs.keySet())), List.copyOf(expected.keySet()), "listed by name");
        Path into = Files.createDirectory(tmp.resolve("into"));
        try (InputStream in = Files.newInputStream(packed.resolve(NativesArchive.ARCHIVE))) {
            NativesArchive.unpack(in, expected, into);
        }
        for (var e : libs.entrySet()) assertArrayEquals(e.getValue(), Files.readAllBytes(into.resolve(e.getKey())), e.getKey());
        try (Stream<Path> files = Files.list(into)) { assertEquals(libs.size(), files.count()); }
    }

    /** The build's packing: the same libraries give the same bytes, whatever their times and the order they're given in. */
    @Test
    void packingIsDeterministic() throws Exception {
        Map<String, byte[]> libs = libraries();
        Path a = pack(libs, "a");
        Map<String, byte[]> reversed = new LinkedHashMap<>();
        new ArrayList<>(libs.keySet()).reversed().forEach(k -> reversed.put(k, libs.get(k)));
        Path b = pack(reversed, "b");
        for (Path f : Files.newDirectoryStream(tmp.resolve("b-libs"))) Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(1_234_567_000L));
        NativesArchive.main(new String[] {tmp.resolve("b-libs").toString(), EXT, tmp.resolve("b").toString()});
        for (String f : List.of(NativesArchive.ARCHIVE, NativesArchive.LIST))
            assertArrayEquals(Files.readAllBytes(a.resolve(f)), Files.readAllBytes(b.resolve(f)), f);
    }

    @Test
    void theHeaderIsPlainUstar() {
        byte[] h = NativesArchive.header("libx.so", 1234);
        assertEquals("libx.so", new String(h, 0, 7, StandardCharsets.US_ASCII));
        assertEquals("00000002322", new String(h, 124, 11, StandardCharsets.US_ASCII));
        assertEquals('0', h[156]);
        assertEquals("ustar\u000000", new String(h, 257, 8, StandardCharsets.US_ASCII));
    }

    @Test
    void refusesAPathOrAnAbsoluteName() throws IOException {
        for (String name : new String[] {"../libx.so", "/tmp/libx.so", "dir/libx.so", "..", ".", ".hidden", "a\\b.so", "lib x.so", "CON", "nul.dll", "Aux", "com1.so", "LPT9.x", "libx.so."}) {
            var e = assertThrows(IOException.class, () -> unpack(tar(entry(name, '0', "x")), Map.of(name, entry(name, "x"))), name);
            assertTrue(e.getMessage().contains("plain library name"), e.getMessage());
        }
        // a name split over ustar's prefix field is a folder too
        byte[] h = NativesArchive.header("libx.so", 1);
        System.arraycopy("..".getBytes(StandardCharsets.US_ASCII), 0, h, 345, 2);
        rechecksum(h);
        var e = assertThrows(IOException.class, () -> unpack(tar(block(h, "x")), Map.of("libx.so", entry("libx.so", "x"))));
        assertTrue(e.getMessage().contains("in a folder"), e.getMessage());
    }

    @Test
    void refusesLinksDevicesAndFolders() {
        Map<Character, String> kinds = Map.of('1', "hard link", '2', "symbolic link", '3', "device", '4', "device", '5', "folder", '6', "FIFO", 'x', "pax header", 'L', "GNU long name");
        for (var k : kinds.entrySet()) {
            var e = assertThrows(IOException.class, () -> unpack(tar(entry("libx.so", k.getKey(), "")), Map.of("libx.so", entry("libx.so", ""))), k.getValue());
            assertTrue(e.getMessage().contains(k.getValue()) && e.getMessage().contains("only regular files"), e.getMessage());
        }
    }

    @Test
    void refusesSizesOverTheCap() {
        String sha = "0".repeat(64);
        var e = assertThrows(IOException.class, () -> NativesArchive.list(sha + " " + (NativesArchive.MAX_FILE + 1) + " libx.so\n"));
        assertTrue(e.getMessage().contains("over the"), e.getMessage());
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 5; i++) many.append(sha).append(' ').append(NativesArchive.MAX_FILE).append(" lib").append(i).append(".so\n");
        e = assertThrows(IOException.class, () -> NativesArchive.list(many.toString()));
        assertTrue(e.getMessage().contains("in all"), e.getMessage());
        // the archive's own header can't claim more than the list gives
        e = assertThrows(IOException.class, () -> unpack(tar(entry("libx.so", '0', "xy")), Map.of("libx.so", entry("libx.so", "x"))));
        assertTrue(e.getMessage().contains("2 bytes"), e.getMessage());
    }

    @Test
    void refusesATruncatedStream() throws IOException {
        Path packed = pack(libraries(), "out");
        var expected = NativesArchive.list(Files.readString(packed.resolve(NativesArchive.LIST)));
        byte[] whole = Files.readAllBytes(packed.resolve(NativesArchive.ARCHIVE));
        for (int cut : new int[] {whole.length - 1, whole.length - 40, whole.length / 2, 100, 10}) {
            Path into = Files.createDirectories(tmp.resolve("cut" + cut));
            var e = assertThrows(IOException.class, () -> NativesArchive.unpack(new java.io.ByteArrayInputStream(whole, 0, cut), expected, into), "cut at " + cut);
            assertTrue(e.getMessage().contains(NativesArchive.ARCHIVE), e.getMessage());
        }
        // a tar that ends without its end blocks, in a whole xz stream
        byte[] noEnd = tar(entry("libx.so", '0', "x"));
        var e = assertThrows(IOException.class, () -> unpack(java.util.Arrays.copyOf(noEnd, 1024), Map.of("libx.so", entry("libx.so", "x"))));
        assertTrue(e.getMessage().contains("truncated"), e.getMessage());
    }

    @Test
    void refusesAHashMismatch() {
        var e = assertThrows(IOException.class, () -> unpack(tar(entry("libx.so", '0', "y")), Map.of("libx.so", entry("libx.so", "x"))));
        assertTrue(e.getMessage().contains("SHA-256"), e.getMessage());
    }

    /** The list and the archive must agree: nothing missing, nothing extra, nothing twice. */
    @Test
    void refusesAListThatDoesNotMatch() {
        var e = assertThrows(IOException.class, () -> unpack(tar(entry("libx.so", '0', "x")),
                Map.of("libx.so", entry("libx.so", "x"), "liby.so", entry("liby.so", "y"))));
        assertTrue(e.getMessage().contains("missing [liby.so]"), e.getMessage());
        e = assertThrows(IOException.class, () -> unpack(tar(entry("libx.so", '0', "x"), entry("libz.so", '0', "z")), Map.of("libx.so", entry("libx.so", "x"))));
        assertTrue(e.getMessage().contains("doesn't list"), e.getMessage());
        e = assertThrows(IOException.class, () -> unpack(tar(entry("libx.so", '0', "x"), entry("libx.so", '0', "x")), Map.of("libx.so", entry("libx.so", "x"))));
        assertTrue(e.getMessage().contains("twice"), e.getMessage());
        for (String bad : new String[] {"", "nonsense\n", "abc 1 libx.so\n", "0".repeat(64) + " 1 ../libx.so\n", "0".repeat(64) + " -1 libx.so\n",
                "0".repeat(64) + " 1 libx.so\n" + "0".repeat(64) + " 1 libx.so\n"})
            assertThrows(IOException.class, () -> NativesArchive.list(bad), bad);
    }

    @Test
    void refusesADamagedHeaderAndTrailingData() {
        byte[] t = tar(entry("libx.so", '0', "x"));
        t[0] = 'L';   // the name changes, the checksum doesn't
        var e = assertThrows(IOException.class, () -> unpack(t, Map.of("libx.so", entry("libx.so", "x"))));
        assertTrue(e.getMessage().contains("checksum"), e.getMessage());
        byte[] trailing = tar(entry("libx.so", '0', "x"));
        trailing[trailing.length - 1] = 1;
        e = assertThrows(IOException.class, () -> unpack(trailing, Map.of("libx.so", entry("libx.so", "x"))));
        assertTrue(e.getMessage().contains("after its end"), e.getMessage());
    }

    // --- through BundledNatives, as NativeLibrary.find does

    @Test
    void findsAndUnpacksALibraryFromAnArchiveJar() throws IOException {
        Map<String, byte[]> libs = libraries();
        String file = libs.keySet().iterator().next();
        try (var loader = loader(archiveJar("natives.jar", "cpu", libs))) {
            assertEquals(List.of("cpu"), BundledNatives.available(loader, PLATFORM, file));
            assertEquals(List.of(), BundledNatives.available(loader, PLATFORM, "libnone.so"));
            Path cache = tmp.resolve("cache");
            Path lib = withCache(cache, loader, () -> BundledNatives.find(name(file))).orElseThrow();
            Path dir = cache.toRealPath().resolve(BundledNatives.version()).resolve(PLATFORM + "-cpu");
            assertEquals(dir.resolve(file), lib);
            for (var e : libs.entrySet()) assertArrayEquals(e.getValue(), Files.readAllBytes(dir.resolve(e.getKey())));
            Object key = Files.readAttributes(lib, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
            // the next run finds it complete and unpacks nothing
            assertEquals(lib, withCache(cache, loader, () -> BundledNatives.find(name(file))).orElseThrow());
            assertEquals(key, Files.readAttributes(lib, java.nio.file.attribute.BasicFileAttributes.class).fileKey(), "unpacked again");
            try (Stream<Path> files = Files.list(dir.getParent())) {
                assertEquals(List.of("." + PLATFORM + "-cpu.lock", PLATFORM + "-cpu"), files.map(p -> p.getFileName().toString()).sorted().toList(), "left a temporary folder");
            }
            if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
                // the user's alone whatever the umask (Fedora's is 002), or every start would take them for changed
                try (Stream<Path> files = Files.list(dir)) {
                    for (Path f : files.toList())
                        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(f)), f.toString());
                }
                // one others could have written to is unpacked again
                Files.setPosixFilePermissions(lib, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw----"));
                withCache(cache, loader, () -> BundledNatives.find(name(file)));
                assertNotEquals(key, Files.readAttributes(lib, java.nio.file.attribute.BasicFileAttributes.class).fileKey(), "kept one others could change");
            }
            // one whose library was cut short (a full disk, say) is unpacked again, whole
            Files.write(lib, new byte[] {1});
            withCache(cache, loader, () -> BundledNatives.find(name(file)));
            assertArrayEquals(libs.get(file), Files.readAllBytes(lib));
        }
    }

    /** A natives jar up to 0.3.14 holds the libraries themselves: each is still copied out alone. */
    @Test
    void stillLoadsAnOldLayoutJar() throws IOException {
        Map<String, byte[]> libs = libraries();
        String file = libs.keySet().iterator().next();
        Path jar = tmp.resolve("old.jar");
        try (JarOutputStream j = new JarOutputStream(Files.newOutputStream(jar))) {
            for (var e : libs.entrySet()) {
                j.putNextEntry(new JarEntry(BundledNatives.ROOT + PLATFORM + "-cpu/" + e.getKey()));
                j.write(e.getValue());
                j.closeEntry();
            }
            stamp(j, "cpu");   // the libraries unpacked, as a jar that isn't packed holds them, stamped as every one is
        }
        try (var loader = loader(jar)) {
            Path cache = tmp.resolve("cache");
            Path lib = withCache(cache, loader, () -> BundledNatives.find(name(file))).orElseThrow();
            assertArrayEquals(libs.get(file), Files.readAllBytes(lib));
            assertTrue(Files.isRegularFile(lib.resolveSibling(file + ".stamp")), "the old way, with its stamp");
            assertFalse(Files.exists(lib.resolveSibling(NativesArchive.LIST)));
        }
    }

    /** A bad archive leaves no folder a later run would use, and says what was wrong. */
    @Test
    void aBadArchiveLeavesNothingTrusted() throws IOException {
        Map<String, byte[]> libs = libraries();
        String file = libs.keySet().iterator().next();
        Path packed = pack(libs, "out");
        String list = Files.readString(packed.resolve(NativesArchive.LIST));
        String wrong = list.replaceFirst("^[0-9a-f]", list.charAt(0) == '0' ? "1" : "0");
        Path jar = tmp.resolve("bad.jar");
        try (JarOutputStream j = new JarOutputStream(Files.newOutputStream(jar))) {
            put(j, BundledNatives.ROOT + PLATFORM + "-cpu/" + NativesArchive.ARCHIVE, Files.readAllBytes(packed.resolve(NativesArchive.ARCHIVE)));
            put(j, BundledNatives.ROOT + PLATFORM + "-cpu/" + NativesArchive.LIST, wrong.getBytes(StandardCharsets.UTF_8));
            stamp(j, "cpu");
        }
        Path cache = tmp.resolve("cache");
        try (var loader = loader(jar)) {
            String first = list.substring(list.indexOf(' ', 65) + 1, list.indexOf('\n'));
            var e = assertThrows(UnsatisfiedLinkError.class, () -> withCache(cache, loader, () -> BundledNatives.find(name(first))));
            assertTrue(e.getMessage().contains("SHA-256"), e.getMessage());
            Path versioned = cache.resolve(BundledNatives.version());
            try (Stream<Path> files = Files.list(versioned)) {
                assertEquals(List.of("." + PLATFORM + "-cpu.lock"), files.map(p -> p.getFileName().toString()).toList(), "left part of a folder");
            }
        }
        // a part-unpacked folder a crashed run left is cleared, and never taken for a cache
        Path versioned = cache.resolve(BundledNatives.version());
        Files.writeString(Files.createDirectories(versioned.resolve("." + PLATFORM + "-cpu.part-crashed")).resolve(file), "half");
        Files.writeString(Files.createDirectories(versioned.resolve(PLATFORM + "-cpu")).resolve(file), "half, in place");
        try (var loader = loader(archiveJar("good.jar", "cpu", libs))) {
            Path lib = withCache(cache, loader, () -> BundledNatives.find(name(file))).orElseThrow();
            assertArrayEquals(libs.get(file), Files.readAllBytes(lib));
            assertFalse(Files.exists(versioned.resolve("." + PLATFORM + "-cpu.part-crashed")));
        }
    }

    /** A link someone put where the lock file goes isn't followed: opening it would create a file wherever it points. */
    @Test
    void theLockFileIsNeverALink() throws IOException {
        Path jar = archiveJar("natives.jar", "cpu", libraries());
        Path versioned = Files.createDirectories(tmp.resolve("cache/v"));
        Path elsewhere = tmp.resolve("elsewhere");
        Files.createSymbolicLink(versioned.resolve("." + PLATFORM + "-cpu.lock"), elsewhere);
        try (var loader = loader(jar)) {
            URL archive = loader.getResource(BundledNatives.ROOT + PLATFORM + "-cpu/" + NativesArchive.ARCHIVE);
            URL list = loader.getResource(BundledNatives.ROOT + PLATFORM + "-cpu/" + NativesArchive.LIST);
            assertThrows(IOException.class, () -> BundledNatives.unpacked(archive, list, versioned, PLATFORM + "-cpu", false));
        }
        assertFalse(Files.exists(elsewhere, java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }

    /** Many at once in this JVM; ExtractInOtherJvms does it across processes. */
    @Test
    void severalUnpackingAtOnceLeaveOneWholeFolder() throws Exception {
        Map<String, byte[]> libs = libraries();
        Path packed = pack(libs, "out");
        String text = Files.readString(packed.resolve(NativesArchive.LIST));
        Path jar = archiveJar("natives.jar", "cpu", libs);
        Path versioned = Files.createDirectories(tmp.resolve("cache/v"));
        try (var loader = loader(jar); var pool = Executors.newFixedThreadPool(6)) {
            URL archive = loader.getResource(BundledNatives.ROOT + PLATFORM + "-cpu/" + NativesArchive.ARCHIVE);
            URL list = loader.getResource(BundledNatives.ROOT + PLATFORM + "-cpu/" + NativesArchive.LIST);
            List<Future<Path>> runs = new ArrayList<>();
            for (int i = 0; i < 6; i++) runs.add(pool.submit(() -> BundledNatives.unpacked(archive, list, versioned, PLATFORM + "-cpu", true)));
            for (var r : runs) {
                Path dir = r.get();
                for (var e : libs.entrySet()) assertArrayEquals(e.getValue(), Files.readAllBytes(dir.resolve(e.getKey())));
            }
            assertEquals(text, Files.readString(versioned.resolve(PLATFORM + "-cpu").resolve(NativesArchive.LIST)));
        }
    }

    /** Two JVMs unpacking the same jar to the same cache at once: each gets a whole folder, and one folder is left. */
    @Test
    void twoJvmsUnpackingAtOnceLeaveOneWholeFolder() throws Exception {
        Map<String, byte[]> libs = libraries();
        Path jar = archiveJar("natives.jar", "cpu", libs);
        Path cache = tmp.resolve("cache");
        String file = libs.keySet().iterator().next();
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path") + java.io.File.pathSeparator + jar;
        List<Process> jvms = new ArrayList<>();
        for (int i = 0; i < 3; i++)
            jvms.add(new ProcessBuilder(javaBin, "-Dfornax.cache.dir=" + cache, "-Dfornax.backend=cpu", "-cp", cp, ForkedMains.FindNatives.class.getName(), name(file))
                    .redirectErrorStream(true).start());
        for (Process p : jvms) {
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, p.waitFor(), out);
            assertArrayEquals(libs.get(file), Files.readAllBytes(Path.of(out.strip())));
        }
        try (Stream<Path> files = Files.list(cache.resolve(BundledNatives.version()))) {
            assertEquals(List.of("." + PLATFORM + "-cpu.lock", PLATFORM + "-cpu"), files.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    // --- helpers

    /** Three libraries that share most of their bytes, as the engines' do, with some of their own. */
    private static Map<String, byte[]> libraries() {
        Random r = new Random(794);
        byte[] shared = new byte[300_000];
        r.nextBytes(shared);
        Map<String, byte[]> libs = new LinkedHashMap<>();
        for (String n : new String[] {"fornax_b", "fornax_a", "stable-diffusion"}) {
            byte[] own = new byte[1000 + r.nextInt(5000)];
            r.nextBytes(own);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.writeBytes(own);
            b.writeBytes(shared);
            libs.put(System.mapLibraryName(n), b.toByteArray());
        }
        return libs;
    }

    /** The library name System.mapLibraryName turns into this file, as find() takes it. */
    private static String name(String file) { return file.replaceFirst("^lib", "").replaceFirst("\\.(so|dylib|dll)$", ""); }

    private static final String EXT = System.mapLibraryName("x").replaceFirst(".*\\.", "");

    private Path pack(Map<String, byte[]> libs, String name) throws IOException {
        Path dir = Files.createDirectories(tmp.resolve(name + "-libs"));
        List<Path> files = new ArrayList<>();
        for (var e : libs.entrySet()) files.add(Files.write(dir.resolve(e.getKey()), e.getValue()));
        Path out = Files.createDirectories(tmp.resolve(name));
        NativesArchive.pack(files, out.resolve(NativesArchive.ARCHIVE), out.resolve(NativesArchive.LIST));
        return out;
    }

    private Path archiveJar(String jarName, String backend, Map<String, byte[]> libs) throws IOException {
        Path packed = pack(libs, jarName + "-packed");
        Path jar = tmp.resolve(jarName);
        try (JarOutputStream j = new JarOutputStream(Files.newOutputStream(jar))) {
            for (String f : List.of(NativesArchive.ARCHIVE, NativesArchive.LIST))
                put(j, BundledNatives.ROOT + PLATFORM + "-" + backend + "/" + f, Files.readAllBytes(packed.resolve(f)));
            stamp(j, backend);
        }
        return jar;
    }

    /** This build's stamp ({@link BundledNatives#STAMP}) for {@code backend}'s natives, as every natives jar carries one. */
    private static void stamp(JarOutputStream j, String backend) throws IOException {
        put(j, BundledNatives.ROOT + PLATFORM + "-" + backend + "/" + BundledNatives.STAMP,
                NativesStamps.matching(PLATFORM + "-" + backend).getBytes(StandardCharsets.UTF_8));
    }

    private static void put(JarOutputStream j, String entry, byte[] bytes) throws IOException {
        j.putNextEntry(new JarEntry(entry));
        j.write(bytes);
        j.closeEntry();
    }

    private void unpack(byte[] tar, Map<String, NativesArchive.Entry> expected) throws IOException {
        Path into = Files.createTempDirectory(tmp, "into");
        ByteArrayOutputStream xz = new ByteArrayOutputStream();
        try (OutputStream out = new XZOutputStream(xz, new LZMA2Options(1))) { out.write(tar); }
        NativesArchive.unpack(new java.io.ByteArrayInputStream(xz.toByteArray()), expected, into);
    }

    private static NativesArchive.Entry entry(String name, String content) {
        byte[] b = content.getBytes(StandardCharsets.UTF_8);
        return new NativesArchive.Entry(name, b.length, HexFormat.of().formatHex(NativesArchive.sha256().digest(b)));
    }

    /** A ustar entry of type {@code type}, with {@code name} written as given. */
    private static byte[] entry(String name, char type, String content) {
        byte[] h = NativesArchive.header("placeholder", content.length());
        java.util.Arrays.fill(h, 0, 100, (byte) 0);
        byte[] n = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(n, 0, h, 0, Math.min(n.length, 100));
        h[156] = (byte) type;
        rechecksum(h);
        return block(h, content);
    }

    private static byte[] block(byte[] header, String content) {
        byte[] c = content.getBytes(StandardCharsets.UTF_8);
        byte[] b = new byte[512 + (c.length + 511) / 512 * 512];
        System.arraycopy(header, 0, b, 0, 512);
        System.arraycopy(c, 0, b, 512, c.length);
        return b;
    }

    private static void rechecksum(byte[] h) {
        java.util.Arrays.fill(h, 148, 156, (byte) ' ');
        long sum = 0;
        for (byte b : h) sum += b & 0xff;
        byte[] s = String.format("%06o\0 ", sum).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(s, 0, h, 148, 8);
    }

    /** The entries, then the two zero blocks that end an archive. */
    private static byte[] tar(byte[]... entries) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (byte[] e : entries) b.writeBytes(e);
        b.writeBytes(new byte[1024]);
        return b.toByteArray();
    }

    private static <T> T withCache(Path cache, ClassLoader loader, java.util.function.Supplier<T> find) {
        String before = System.getProperty("fornax.cache.dir");
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        try {
            System.setProperty("fornax.cache.dir", cache.toString());
            Thread.currentThread().setContextClassLoader(loader);
            return find.get();
        } finally {
            Thread.currentThread().setContextClassLoader(context);
            if (before == null) System.clearProperty("fornax.cache.dir"); else System.setProperty("fornax.cache.dir", before);
        }
    }

    private static URLClassLoader loader(Path... jars) throws IOException {
        URL[] urls = new URL[jars.length];
        for (int i = 0; i < jars.length; i++) urls[i] = jars[i].toUri().toURL();
        return new URLClassLoader(urls, null);
    }
}
