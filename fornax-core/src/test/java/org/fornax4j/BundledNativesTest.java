package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BundledNativesTest {
    @TempDir Path tmp;

    @Test
    void namesPlatformsTheWayNativesJarsDo() {
        assertEquals("linux-x86_64", BundledNatives.platform("Linux", "amd64"));
        assertEquals("linux-aarch64", BundledNatives.platform("Linux", "aarch64"));
        assertEquals("macos-aarch64", BundledNatives.platform("Mac OS X", "aarch64"));
        assertEquals("macos-x86_64", BundledNatives.platform("Mac OS X", "x86_64"));
        assertEquals("windows-x86_64", BundledNatives.platform("Windows 11", "amd64"));
        // Names other JVMs and tools use: arm64 (as uname -m says on macOS), x86_64 on Linux, Darwin
        assertEquals("macos-aarch64", BundledNatives.platform("Mac OS X", "arm64"));
        assertEquals("macos-aarch64", BundledNatives.platform("Darwin", "arm64"));
        assertEquals("linux-x86_64", BundledNatives.platform("Linux", "x86_64"));
    }

    @Test
    void findsTheBackendsOnTheClasspathInOrderOfPreference() throws IOException {
        try (var loader = loader(jar("natives.jar", Map.of(
                "org/fornax4j/natives/linux-x86_64-cpu/libfornax_llama.so", "cpu",
                "org/fornax4j/natives/linux-x86_64-vulkan/libfornax_llama.so", "vulkan",
                "org/fornax4j/natives/linux-x86_64-cuda/libfornax_llama.so", "cuda",
                "org/fornax4j/natives/linux-x86_64-hip/libstable-diffusion.so", "hip",
                "org/fornax4j/natives/linux-aarch64-vulkan/libfornax_llama.so", "arm")))) {
            assertEquals(List.of("cuda", "vulkan", "cpu"), BundledNatives.available(loader, "linux-x86_64", "libfornax_llama.so"));
            assertEquals(List.of("hip"), BundledNatives.available(loader, "linux-x86_64", "libstable-diffusion.so"));
            assertEquals(List.of(), BundledNatives.available(loader, "linux-x86_64", "libfornax_yue2.so"));
            assertEquals(List.of(), BundledNatives.available(loader, "macos-aarch64", "libfornax_llama.so"));
        }
    }

    /** A library with one build for every backend (ONNX Runtime's) lives under {@code <os>-<arch>/}, with no backend. */
    @Test
    void findsALibraryThatHasNoBackend() throws IOException {
        try (var loader = loader(jar("onnxruntime.jar", Map.of(
                "org/fornax4j/natives/linux-x86_64/libonnxruntime.so", "ort",
                "org/fornax4j/natives/linux-x86_64-vulkan/libfornax_llama.so", "vulkan")))) {
            assertEquals("linux-x86_64", BundledNatives.directory(loader, "linux-x86_64", "libonnxruntime.so", null));
            // a backend asked for the engines that have one doesn't stop it being found
            assertEquals("linux-x86_64", BundledNatives.directory(loader, "linux-x86_64", "libonnxruntime.so", "vulkan"));
            assertEquals("linux-x86_64-vulkan", BundledNatives.directory(loader, "linux-x86_64", "libfornax_llama.so", "vulkan"));
            assertNull(BundledNatives.directory(loader, "macos-aarch64", "libonnxruntime.so", null));
            assertNull(BundledNatives.directory(loader, "linux-x86_64", "libfornax_yue2.so", null));
        }
    }

    /** Where a library has builds per backend, those are what's chosen from, as before. */
    @Test
    void backendBuildsAreChosenFromEvenWithOneWithout() throws IOException {
        try (var loader = loader(jar("both.jar", Map.of(
                "org/fornax4j/natives/linux-x86_64/libx.so", "plain",
                "org/fornax4j/natives/linux-x86_64-cpu/libx.so", "cpu")))) {
            assertEquals("linux-x86_64-cpu", BundledNatives.directory(loader, "linux-x86_64", "libx.so", null));
            assertThrows(UnsatisfiedLinkError.class, () -> BundledNatives.directory(loader, "linux-x86_64", "libx.so", "metal"));
        }
    }

    @Test
    void findsBackendsAcrossSeveralJars() throws IOException {
        try (var loader = loader(
                jar("vulkan.jar", Map.of("org/fornax4j/natives/macos-aarch64-vulkan/libfornax_llama.dylib", "v")),
                jar("metal.jar", Map.of("org/fornax4j/natives/macos-aarch64-metal/libfornax_llama.dylib", "m")))) {
            List<String> available = BundledNatives.available(loader, "macos-aarch64", "libfornax_llama.dylib");
            assertEquals(List.of("metal", "vulkan"), available);
            assertEquals("metal", BundledNatives.choose(available, null, "libfornax_llama.dylib"));
        }
    }

    @Test
    void prefersTheFirstAvailableUnlessOneIsAskedFor() {
        List<String> available = List.of("hip", "vulkan", "cpu");
        assertEquals("hip", BundledNatives.choose(available, null, "libfornax_llama.so"));
        assertEquals("hip", BundledNatives.choose(available, " ", "libfornax_llama.so"));
        assertEquals("vulkan", BundledNatives.choose(available, "Vulkan", "libfornax_llama.so"));
        assertEquals("cpu", BundledNatives.choose(available, "cpu", "libfornax_llama.so"));
    }

    @Test
    void failsWhenTheBackendAskedForIsNotThere() {
        var e = assertThrows(UnsatisfiedLinkError.class,
                () -> BundledNatives.choose(List.of("vulkan"), "cuda", "libfornax_llama.so"));
        assertTrue(e.getMessage().contains("'cuda'") && e.getMessage().contains("[vulkan]"), e.getMessage());
    }

    @Test
    void extractsALibraryOnceAndReusesTheCopy() throws IOException {
        String entry = "org/fornax4j/natives/linux-x86_64-vulkan/libfornax_llama.so";
        try (var loader = loader(jar("natives.jar", Map.of(entry, "the library")))) {
            Path dir = tmp.resolve("cache/0.1.0/linux-x86_64-vulkan");
            Path lib = BundledNatives.extract(loader.getResource(entry), dir, "libfornax_llama.so");
            assertEquals(dir.toRealPath().resolve("libfornax_llama.so"), lib);   // macOS's temporary directory is under a link
            assertArrayEquals("the library".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(lib));
            Object first = Files.readAttributes(lib, BasicFileAttributes.class).fileKey();

            Path again = BundledNatives.extract(loader.getResource(entry), dir, "libfornax_llama.so");
            assertEquals(first, Files.readAttributes(again, BasicFileAttributes.class).fileKey(), "re-extracted an unchanged library");
            try (Stream<Path> files = Files.list(dir.toRealPath())) {
                assertEquals(List.of(lib, dir.toRealPath().resolve("libfornax_llama.so.stamp")), files.sorted().toList(), "left a temporary file behind");
            }
        }
    }

    @Test
    void replacesACopyThatDoesNotMatchTheJar() throws IOException {
        String entry = "org/fornax4j/natives/linux-x86_64-vulkan/libfornax_llama.so";
        Path dir = tmp.resolve("cache");
        Files.createDirectories(dir);
        Path lib = dir.resolve("libfornax_llama.so");
        Files.writeString(lib, "a copy with no stamp");
        try (var loader = loader(jar("natives.jar", Map.of(entry, "the whole library")))) {
            BundledNatives.extract(loader.getResource(entry), dir, "libfornax_llama.so");
            assertEquals("the whole library", Files.readString(lib));
        }
        // A rebuilt snapshot: the same size and the same (reproducible) entry time, but different bytes.
        try (var loader = loader(jar("rebuilt.jar", Map.of(entry, "the other library")))) {
            BundledNatives.extract(loader.getResource(entry), dir, "libfornax_llama.so");
            assertEquals("the other library", Files.readString(lib));
        }
    }

    @Test
    void cachesUnderTheDirectoryAskedFor() {
        String before = System.getProperty("fornax.cache.dir");
        try {
            System.setProperty("fornax.cache.dir", tmp.toString());
            assertEquals(tmp, BundledNatives.cacheRoot());
        } finally {
            if (before == null) System.clearProperty("fornax.cache.dir"); else System.setProperty("fornax.cache.dir", before);
        }
    }

    @Test
    void findsExtractsAndReusesACopyInAReadOnlyCache() throws IOException {
        String platform = BundledNatives.platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        String file = System.mapLibraryName("fornax_test");
        Path cache = tmp.resolve("cache");
        try (var loader = loader(jar("natives.jar", Map.of(BundledNatives.ROOT + platform + "-cpu/" + file, "the library")))) {
            Path lib = withCache(cache, loader, () -> BundledNatives.find("fornax_test")).orElseThrow();
            assertEquals(cache.toRealPath().resolve(BundledNatives.version()).resolve(platform + "-cpu").resolve(file), lib);
            assertEquals("the library", Files.readString(lib));

            // A cache made read-only after the first run (a locked-down home) still serves the matching copy.
            assertTrue(lib.getParent().toFile().setWritable(false));
            try {
                assertEquals(lib, withCache(cache, loader, () -> BundledNatives.find("fornax_test")).orElseThrow());
            } finally {
                lib.getParent().toFile().setWritable(true);
            }
            assertTrue(withCache(cache, loader, () -> BundledNatives.find("fornax_none")).isEmpty());
        }
    }

    @Test
    void failsWithTheWayOutWhenTheCacheIsNotWritable() throws IOException {
        String platform = BundledNatives.platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        Path cache = Files.createDirectories(tmp.resolve("read-only"));
        assertTrue(cache.toFile().setWritable(false));
        try (var loader = loader(jar("natives.jar", Map.of(
                BundledNatives.ROOT + platform + "-cpu/" + System.mapLibraryName("fornax_test"), "the library")))) {
            var e = assertThrows(UnsatisfiedLinkError.class, () -> withCache(cache, loader, () -> BundledNatives.find("fornax_test")));
            assertTrue(e.getMessage().contains("-Dfornax.cache.dir"), e.getMessage());
            assertTrue(e.getCause() instanceof IOException, String.valueOf(e.getCause()));
        } finally {
            cache.toFile().setWritable(true);
        }
    }

    @Test
    void severalExtractingAtOnceLeaveOneWholeCopy() throws Exception {
        String entry = "org/fornax4j/natives/linux-x86_64-vulkan/libfornax_llama.so";
        String content = "the library ".repeat(100_000);
        Path dir = tmp.resolve("cache");
        try (var loader = loader(jar("natives.jar", Map.of(entry, content)));
             var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var runs = new java.util.ArrayList<java.util.concurrent.Future<Path>>();
            for (int i = 0; i < 8; i++) runs.add(pool.submit(() -> BundledNatives.extract(loader.getResource(entry), dir, "libfornax_llama.so")));
            for (var r : runs) assertEquals(content, Files.readString(r.get()));
            try (Stream<Path> files = Files.list(dir)) {
                assertEquals(List.of(dir.resolve("libfornax_llama.so"), dir.resolve("libfornax_llama.so.stamp")), files.sorted().toList());
            }
        }
    }

    /** A natives jar built from other native sources, or saying nothing of them (0.4.3's and before), is refused, naming both versions. */
    @Test
    void aNativesJarFromOtherSourcesIsRefused() throws IOException {
        String platform = BundledNatives.platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        String dir = platform + "-cpu", file = System.mapLibraryName("fornax_test");
        String entry = BundledNatives.ROOT + dir + "/" + file, stamp = BundledNatives.ROOT + dir + "/" + BundledNatives.STAMP;
        var expected = BundledNatives.expected();
        Path cache = tmp.resolve("cache");
        try (var loader = loader(unstampedJar("other.jar", Map.of(entry, "the library", stamp, NativesStamps.stamp("0.4.9", dir, "0ther"))))) {
            var e = assertThrows(UnsatisfiedLinkError.class, () -> withCache(cache, loader, () -> BundledNatives.find("fornax_test")));
            assertTrue(e.getMessage().contains("in other.jar (fornax-natives 0.4.9) were built from other native sources"), e.getMessage());
            assertTrue(e.getMessage().contains("needs fornax-natives " + expected.version()), e.getMessage());
            assertTrue(e.getMessage().contains("runtimeOnly(\"org.fornax4j:fornax-natives-" + dir + "\")"), e.getMessage());
        }
        // a stamp that names no inputs says nothing of the sources, as none does
        try (var loader = loader(unstampedJar("blank.jar", Map.of(entry, "the library", stamp, "Fornax4j natives 0.4.9: llama.cpp\n")))) {
            var e = assertThrows(UnsatisfiedLinkError.class, () -> withCache(cache, loader, () -> BundledNatives.find("fornax_test")));
            assertTrue(e.getMessage().contains("in blank.jar (fornax-natives 0.4.9) were built from other native sources"), e.getMessage());
        }
        try (var loader = loader(unstampedJar("old.jar", Map.of(entry, "the library")))) {
            var e = assertThrows(UnsatisfiedLinkError.class, () -> withCache(cache, loader, () -> BundledNatives.find("fornax_test")));
            assertTrue(e.getMessage().contains("natives in old.jar don't say what they were built from"), e.getMessage());
            assertTrue(e.getMessage().contains("needs fornax-natives " + expected.version()), e.getMessage());
        }
        // the same sources at another version (a SNAPSHOT build's jar, say) are the same natives
        try (var loader = loader(unstampedJar("same.jar", Map.of(entry, "the library", stamp, NativesStamps.stamp("9.9.9-SNAPSHOT", dir, expected.inputs()))))) {
            assertTrue(withCache(cache, loader, () -> BundledNatives.find("fornax_test")).isPresent());
        }
        // a stamp written with Windows line endings reads the same
        try (var loader = loader(unstampedJar("crlf.jar", Map.of(entry, "the library", stamp, NativesStamps.matching(dir).replace("\n", "\r\n"))))) {
            assertTrue(withCache(cache, loader, () -> BundledNatives.find("fornax_test")).isPresent());
        }
        // a fornax-core built without natives-expected.properties checks nothing, stamp or none
        try (var loader = loader(unstampedJar("none.jar", Map.of(entry, "the library")))) {
            BundledNatives.checkStamp(loader.getResource(entry), dir, null);
        }
        // ONNX Runtime's jars (<os>-<arch>/, no backend) carry no stamp, and need none
        try (var loader = loader(unstampedJar("ort.jar", Map.of(BundledNatives.ROOT + platform + "/" + file, "one build for every backend")))) {
            assertTrue(withCache(cache, loader, () -> BundledNatives.find("fornax_test")).isPresent());
        }
    }

    /** Fornax4j's build writes what its natives are: the version and the inputs pinned in native/natives.properties. */
    @Test
    void knowsTheNativesItBindsTo() throws IOException {
        var expected = BundledNatives.expected();
        assertNotNull(expected, "no org/fornax4j/natives-expected.properties: build.gradle writes it");
        var pinned = new java.util.Properties();
        try (var in = Files.newInputStream(Path.of(System.getProperty("user.dir")).getParent().resolve("native/natives.properties"))) { pinned.load(in); }
        assertEquals(pinned.getProperty("artifact.inputs"), expected.inputs());
        assertFalse(expected.version().isBlank());
    }

    /** Runs find with this cache directory and this loader as the context class loader. */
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

    /** A jar of {@code entries}, with this build's stamp beside each engines' natives folder's ({@link NativesStamps#stamped}). */
    private Path jar(String name, Map<String, String> entries) throws IOException { return unstampedJar(name, NativesStamps.stamped(entries)); }

    private Path unstampedJar(String name, Map<String, String> entries) throws IOException {
        Path jar = tmp.resolve(name);
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream j = new JarOutputStream(out)) {
            for (var e : entries.entrySet()) {
                JarEntry entry = new JarEntry(e.getKey());
                entry.setTime(1_700_000_000_000L);
                j.putNextEntry(entry);
                j.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                j.closeEntry();
            }
        }
        return jar;
    }

    private static URLClassLoader loader(Path... jars) throws IOException {
        URL[] urls = new URL[jars.length];
        for (int i = 0; i < jars.length; i++) urls[i] = jars[i].toUri().toURL();
        return new URLClassLoader(urls, null);
    }

    static void posix(Path p) { org.junit.jupiter.api.Assumptions.assumeTrue(p.getFileSystem().supportedFileAttributeViews().contains("posix")); }

    static void mode(Path p, String m) throws Exception { Files.setPosixFilePermissions(p, java.nio.file.attribute.PosixFilePermissions.fromString(m)); }

    /** A library another user put there, with the stamp of the one in the jar, is not loaded. */
    @Test void whatOthersCouldHaveWrittenIsExtractedAgain(@TempDir Path tmp) throws Exception {
        posix(tmp);
        Path source = Files.writeString(tmp.resolve("libx.so"), "ours");
        var url = source.toUri().toURL();
        Path dir = tmp.resolve("cache/1/linux");
        Path lib = BundledNatives.extract(url, dir, "libx.so"), stamp = dir.resolve("libx.so.stamp");
        for (Path made : new Path[] {dir, dir.getParent(), dir.getParent().getParent()})
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(made)), made.toString());
        // one that is ours alone is kept as it is (the stamp is what says it matches)
        Files.writeString(lib, "kept");
        assertEquals("kept", Files.readString(BundledNatives.extract(url, dir, "libx.so")));
        for (Path loose : new Path[] {dir, lib, stamp})
            for (String m : new String[] {"rwxrwx---", "rwx----w-"}) {
                Files.writeString(lib, "theirs");
                mode(loose, m);
                assertEquals("ours", Files.readString(BundledNatives.extract(url, dir, "libx.so")), loose + " " + m);
                assertEquals("rwx", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)).substring(0, 3));
                assertFalse(Files.getPosixFilePermissions(loose).contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE));
                assertFalse(Files.getPosixFilePermissions(loose).contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE));
            }
        // a link to a library elsewhere is not one of ours
        Path elsewhere = Files.writeString(tmp.resolve("elsewhere.so"), "theirs");
        Files.delete(lib);
        Files.createSymbolicLink(lib, elsewhere);
        assertEquals("ours", Files.readString(BundledNatives.extract(url, dir, "libx.so")));
        assertEquals("theirs", Files.readString(elsewhere), "and it isn't written through");
    }

    /** "/" stands in for a directory of another user: it can't be chowned without being root. */
    @Test void aDirectoryOfRootsIsTrustedAndOneOthersMayWriteToIsRefused() throws Exception {
        Path shared = Path.of("/tmp");
        posix(shared);
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getOwner(shared).getName().equals("root")
                && !System.getProperty("user.name").equals("root")
                && Files.getPosixFilePermissions(shared).contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE));
        var e = assertThrows(java.io.IOException.class, () -> BundledNatives.makeOurs(shared));
        assertTrue(e.getMessage().contains("can be written to by others"), e.getMessage());
        assertTrue(BundledNatives.makeOurs(Path.of("/usr")));
    }

    @Test void aDirectoryOthersCanReplaceIsRefused(@TempDir Path tmp) throws Exception {
        posix(tmp);
        Path parent = Files.createDirectory(tmp.resolve("parent")), dir = Files.createDirectory(parent.resolve("cache"));
        mode(parent, "rwxrwxrwx");
        var e = assertThrows(IOException.class, () -> BundledNatives.makeOurs(dir));
        assertTrue(e.getMessage().contains("in place of"), e.getMessage());
        Path link = Files.createSymbolicLink(Files.createDirectory(tmp.resolve("mine")).resolve("link"), dir);
        assertThrows(IOException.class, () -> BundledNatives.makeOurs(link), "through a link too");
        Path deep = Files.createDirectories(dir.resolve("one/two"));   // not only the directory just above
        assertThrows(IOException.class, () -> BundledNatives.makeOurs(deep));
        Files.setAttribute(parent, "unix:mode", 01777);   // as /tmp is
        assertTrue(BundledNatives.makeOurs(dir));
        assertTrue(BundledNatives.makeOurs(link), "a user's own link, to another disk say, is fine");
        Files.setAttribute(parent, "unix:mode", 0777);
        Path good = Files.createDirectory(tmp.resolve("good"));
        Path loose = Files.createSymbolicLink(parent.resolve("loose"), good);
        assertThrows(IOException.class, () -> BundledNatives.makeOurs(loose), "a link others can replace");
        mode(parent, "rwxrwx---");
        var at = Files.readAttributes(parent, java.nio.file.attribute.PosixFileAttributes.class);
        if (at.group().getName().equals(at.owner().getName())) assertTrue(BundledNatives.makeOurs(dir), "the user's own group");
        else assertThrows(IOException.class, () -> BundledNatives.makeOurs(dir));
    }

    @Test void onlyTheUsersAndRootsAreTrusted() {
        assertTrue(BundledNatives.trusted("me", "me"));
        assertTrue(BundledNatives.trusted("root", "me"));
        assertFalse(BundledNatives.trusted("them", "me"));
    }

    @Test void aRelativeCacheIsRefused() {
        String before = System.getProperty("fornax.cache.dir");
        try {
            for (String relative : new String[] {"cache", ".", "../cache"}) {
                System.setProperty("fornax.cache.dir", relative);
                assertTrue(assertThrows(UnsatisfiedLinkError.class, BundledNatives::cacheRoot).getMessage().contains("full path"), relative);
            }
        } finally {
            if (before == null) System.clearProperty("fornax.cache.dir"); else System.setProperty("fornax.cache.dir", before);
        }
    }

    /** What was checked is what is loaded: the library's path has no link in it that could be pointed elsewhere. */
    @Test void theLibraryIsLoadedFromWhereItReallyIs(@TempDir Path tmp) throws Exception {
        posix(tmp);
        Path source = Files.writeString(tmp.resolve("libx.so"), "ours"), real = Files.createDirectory(tmp.resolve("real"));
        Path link = Files.createSymbolicLink(tmp.resolve("link"), real);
        assertEquals(real.toRealPath().resolve("libx.so"), BundledNatives.extract(source.toUri().toURL(), link, "libx.so"));
    }

    /** One whose owner could change its permissions at any time, as another user sees this one's own. */
    @Test void aDirectoryOfAnotherUsersCanBeReplaced(@TempDir Path tmp) throws Exception {
        posix(tmp);
        mode(tmp, "rwx------");
        String me = Files.getOwner(tmp).getName();
        assertFalse(BundledNatives.replaceable(tmp, me));
        if (!me.equals("root")) assertTrue(BundledNatives.replaceable(tmp, "someone-else"));
        assertFalse(BundledNatives.replaceable(Path.of("/"), "someone-else"), "root's");
    }

    @Test void onlyAnOwnerTheNamespaceDoesntHaveIsTheSystems() {
        for (String map : new String[] {"         0       1000          1\n", "0 1000 1\n1 100000 65533", "1000 1000 1", "65535 1 10"})
            assertTrue(BundledNatives.unmapped(map), map);
        for (String map : new String[] {"         0          0 4294967295\n", "0 1000 1\n1 100000 65536", "65534 1000 1", "0 0 65535", "", " \n", "what", "0 0"})
            assertFalse(BundledNatives.unmapped(map), map);
    }

    @Test void onlyTheSystemsOwnDirectoriesMayBeOfAnOwnerItDoesntHave(@TempDir Path tmp) throws Exception {
        posix(tmp);
        for (String d : new String[] {"/", "/usr", "/home", "/usr/../usr"}) if (Files.isDirectory(Path.of(d)) && !Files.isSymbolicLink(Path.of(d))) assertTrue(BundledNatives.systems(Path.of(d)), d);
        for (Path d : new Path[] {tmp, Path.of("/usr/lib"), Path.of("/etc")}) assertFalse(BundledNatives.systems(d), d.toString());
        Path link = Files.createSymbolicLink(tmp.resolve("usr"), Path.of("/usr/lib"));
        assertFalse(BundledNatives.systems(link));
    }
}
