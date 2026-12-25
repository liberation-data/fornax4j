package org.fornax4j;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.stream.Stream;

/**
 * Native libraries packaged in Fornax's natives jars ({@code org.fornax4j:fornax-natives-<os>-<arch>-<backend>}), found
 * on the classpath and extracted to a cache directory, since a shared library can't be loaded from inside a jar.
 *
 * <p>A natives jar holds its libraries under {@code org/fornax4j/natives/<os>-<arch>-<backend>/}, for example
 * {@code org/fornax4j/natives/linux-x86_64-vulkan/libfornax_llama.so}. When jars for several backends are on the
 * classpath, the one named by {@code -Dfornax.backend} or {@code FORNAX_BACKEND} is used, else the first of
 * {@link #BACKENDS}. A library with one build for every backend (ONNX Runtime's) is under
 * {@code org/fornax4j/natives/<os>-<arch>/} instead ({@link #directory}). Libraries are extracted to {@code <cache>/<fornax version>/<os>-<arch>-<backend>/}, where
 * {@code <cache>} is {@code -Dfornax.cache.dir} or {@code FORNAX_CACHE_DIR}, else the platform's user cache directory
 * ({@code ~/Library/Caches/fornax} on macOS, {@code $XDG_CACHE_HOME/fornax} or {@code ~/.cache/fornax} elsewhere).
 *
 * <p>Since 0.3.15 the engines' natives jars hold their libraries as one {@code natives.tar.xz} and a
 * {@code natives.sha256} listing them ({@link NativesArchive}), under half the size; a folder with
 * {@code natives.tar.xz} in it is unpacked whole ({@link #unpacked}). A folder without one holds the libraries
 * themselves, as natives jars up to 0.3.14 and ONNX Runtime's do, and each is copied out alone ({@link #extract}).
 *
 * <p>"The classpath" is what fornax-core's own class loader sees, then the thread's context loader, then the system
 * loader ({@link #loaders()}): a library is taken from the first whose natives can be used ({@link #natives}), and the
 * backend is chosen among that loader's jars alone.
 */
final class BundledNatives {
    static final String ROOT = "org/fornax4j/natives/";

    /** Backends in order of preference when more than one is on the classpath: Metal is macOS only. */
    static final List<String> BACKENDS = List.of("metal", "cuda", "hip", "vulkan", "cpu");

    private BundledNatives() {}

    /**
     * The extracted file for library {@code name} from a natives jar on the classpath, of the backend this JVM's
     * settings name now, or empty if there is none.
     */
    static Optional<Path> find(String name) { return find(name, requestedBackend()).map(Found::path); }

    /**
     * A library's file, and the backend whose natives jar it was taken from: null for a library with one build for
     * every backend (ONNX Runtime's), which says nothing of the backend, and for one {@link NativeLibrary} found
     * elsewhere than in a natives jar.
     */
    record Found(Path path, String backend) {}

    /**
     * {@link #find(String)} of the backend {@code requested} (null for the first of {@link #BACKENDS} there is), with
     * the backend it was taken from. {@link NativeLibrary}'s loads ask for the backend this JVM's natives first loaded
     * with, and record the one a library opened was taken from, so that every library of a JVM comes from one
     * backend's natives (#1273).
     */
    static Optional<Found> find(String name, String requested) {
        String file = System.mapLibraryName(name);
        String platform = platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        Natives natives = natives(loaders(), platform, file, requested, expected());
        if (natives == null) return Optional.empty();
        ClassLoader loader = natives.loader();
        String dir = natives.dir();
        String backend = dir.equals(platform) ? null : dir.substring(platform.length() + 1);
        try {
            // whoever can write to the directories above could put another in this one's place
            Path root = cacheRoot();
            boolean ours = makeOurs(root);
            Path versioned = root.toRealPath().resolve(version());
            ours &= makeOurs(versioned);
            URL archive = loader.getResource(ROOT + dir + "/" + NativesArchive.ARCHIVE);
            URL from = archive != null ? archive : loader.getResource(ROOT + dir + "/" + file);
            Path lib = archive != null
                    ? unpacked(archive, loader.getResource(ROOT + dir + "/" + NativesArchive.LIST), versioned, dir, ours).resolve(file)
                    : extract(from, versioned.resolve(dir), file, ours);
            if (verbose()) System.err.println("fornax: " + name + " from " + dir + " natives, at " + lib);
            return Optional.of(new Found(lib, backend));
        } catch (IOException e) {
            UnsatisfiedLinkError err = new UnsatisfiedLinkError("Fornax could not extract " + file + " (" + dir + ") to "
                    + cacheRoot() + " (" + e.getMessage() + "). Set -Dfornax.cache.dir=<dir> to extract it somewhere writable.");
            err.initCause(e);
            throw err;
        }
    }

    /** The loader {@link #find} takes a library from, and the directory under {@link #ROOT} it takes it from. */
    record Natives(ClassLoader loader, String dir) {}

    /**
     * Where to take {@code file} from: the first of {@code loaders} with a build of it that can be used, of the backend
     * {@code requested} ({@link #choose}) and, for the engines' natives, built per backend (not ONNX Runtime's, under
     * {@code <os>-<arch>/} alone), stamped as built from the sources this fornax-core binds to ({@link #checkStamp}).
     * A loader whose build can't be is passed over for a later one's that can (fornax-core's own loader seeing a stale
     * natives jar, or only another backend's, and an app server's webapp loader the right one), so the order of the
     * loaders never refuses what one of them has. Null if none has a build of it; if some have but none can be used,
     * what refused the first's.
     */
    static Natives natives(List<ClassLoader> loaders, String platform, String file, String requested, Expected expected) {
        UnsatisfiedLinkError refused = null;
        for (ClassLoader l : loaders) {
            try {
                String dir = directory(l, platform, file, requested);
                if (dir == null) continue;
                if (!dir.equals(platform)) {
                    URL archive = l.getResource(ROOT + dir + "/" + NativesArchive.ARCHIVE);
                    checkStamp(archive != null ? archive : l.getResource(ROOT + dir + "/" + file), dir, expected);
                }
                return new Natives(l, dir);
            } catch (UnsatisfiedLinkError e) {
                if (refused == null) refused = e;
            }
        }
        if (refused != null) throw refused;
        return null;
    }

    /** Beside an engines' natives jar's libraries: the jar's version and the hash of the native sources they were built from. */
    static final String STAMP = "SOURCE.txt";

    /**
     * The natives this fornax-core binds to: the fornax-natives version its build named, and the hash of the native
     * sources those are built from ({@code org/fornax4j/natives-expected.properties}, which Fornax4j's build writes).
     *
     * @param version the fornax-natives version
     * @param inputs  the hash, as native/natives.properties' {@code artifact.inputs} pins it
     */
    record Expected(String version, String inputs) {}

    private static volatile Expected expected;

    /** {@link Expected}, read once; null for a fornax-core built without it (not by Fornax4j's build), which checks nothing. */
    static Expected expected() {
        Expected e = expected;
        if (e != null) return e;
        try (InputStream in = BundledNatives.class.getResourceAsStream("natives-expected.properties")) {
            if (in == null) return null;
            var p = new java.util.Properties();
            p.load(in);
            return expected = new Expected(p.getProperty("version", "?"), p.getProperty("inputs", ""));
        } catch (IOException e2) {
            throw new UnsatisfiedLinkError("Fornax could not read fornax-core's natives-expected.properties: " + e2.getMessage());
        }
    }

    /**
     * Refuses the natives jar that {@code library} (a resource in its {@code dir}) is in, unless its {@link #STAMP} says
     * it was built from the native sources this fornax-core binds to ({@code expected}; null checks nothing). Its
     * functions are called by name and signature with nothing to check them by, so one built from other sources (an
     * older or newer fornax-natives than the one the BOM names, pinned by hand) could crash the JVM or compute wrong. A
     * jar without a stamp is refused too: every natives jar since 0.4.4 has one, so one without is from 0.4.3 or before.
     * A library folder given by {@code fornax.library.path} or {@code FORNAX_LIBRARY_PATH} is the user's to vouch for,
     * and isn't checked.
     */
    static void checkStamp(URL library, String dir, Expected expected) {
        if (expected == null || library == null) return;
        String u = library.toExternalForm();
        String jar = u.startsWith("jar:") && u.contains("!/") ? u.substring(u.lastIndexOf('/', u.indexOf("!/")) + 1, u.indexOf("!/")) : u;
        String text;
        try {
            URL stamp = java.net.URI.create(u.substring(0, u.lastIndexOf('/') + 1) + STAMP).toURL();
            text = read(stamp);
        } catch (IOException | IllegalArgumentException e) {
            text = null;   // no stamp
        }
        String needs = " This fornax-core needs fornax-natives " + expected.version() + ": import org.fornax4j:fornax-bom and give"
                + " the natives jar no version of its own (Gradle: runtimeOnly(\"org.fornax4j:fornax-natives-" + dir + "\")), or pin"
                + " fornax-natives-" + dir + " at " + expected.version() + ".";
        if (text == null)
            throw new UnsatisfiedLinkError("The " + dir + " natives in " + jar + " don't say what they were built from, as natives jars"
                    + " before 0.4.4 don't, so Fornax can't tell they match the functions this fornax-core calls." + needs);
        String version = "?", inputs = null;
        for (String line : text.split("\\R")) {
            if (line.startsWith("Fornax4j natives ")) version = line.substring("Fornax4j natives ".length()).split("[:, ]", 2)[0];
            if (line.startsWith("inputs: ")) inputs = line.substring("inputs: ".length()).strip();
        }
        if (!expected.inputs().equals(inputs))
            throw new UnsatisfiedLinkError("The " + dir + " natives in " + jar + " (fornax-natives " + version + ") were built from other"
                    + " native sources than this fornax-core binds to, so their functions may not be the ones it calls." + needs);
    }

    /** {@link NativeLibrary#bundledSet}: the folder every library {@code list} names was extracted to, or empty. */
    static Optional<Path> set(String list) {
        String platform = platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        ClassLoader loader = first(loaders(), l -> l.getResource(ROOT + platform + "/" + list) != null);
        if (loader == null) return Optional.empty();
        URL listed = loader.getResource(ROOT + platform + "/" + list);
        try {
            var expected = NativesArchive.list(read(listed));
            Path root = cacheRoot();
            boolean ours = makeOurs(root);
            Path versioned = root.toRealPath().resolve(version());
            ours &= makeOurs(versioned);
            Path dir = null;
            for (var e : expected.values()) {
                URL resource = loader.getResource(ROOT + platform + "/" + e.name());
                if (resource == null) throw new UnsatisfiedLinkError("the natives jar's " + platform + "/" + list + " lists " + e.name() + ", which it hasn't got");
                Path lib = extract(resource, versioned.resolve(platform), e.name(), ours);
                dir = lib.getParent();
                if (Files.size(lib) != e.size() || !e.sha256().equals(sha256(lib)))
                    throw new UnsatisfiedLinkError(lib + " isn't the " + e.name() + " that " + platform + "/" + list + " lists (its size or SHA-256 differs)");
            }
            if (verbose()) System.err.println("fornax: " + expected.keySet() + " from " + platform + " natives, at " + dir);
            return Optional.of(dir);
        } catch (IOException e) {
            UnsatisfiedLinkError err = new UnsatisfiedLinkError("Fornax could not extract the libraries " + list + " lists (" + platform + ") to "
                    + cacheRoot() + " (" + e.getMessage() + "). Set -Dfornax.cache.dir=<dir> to extract them somewhere writable.");
            err.initCause(e);
            throw err;
        }
    }

    private static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            return java.util.HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // every JDK has SHA-256
        }
    }

    /** {@code <os>-<arch>} as natives jars name it: {@code linux-x86_64}, {@code macos-aarch64}, ... */
    static String platform(String osName, String osArch) {
        String n = osName.toLowerCase(Locale.ROOT);
        String os = n.contains("mac") || n.contains("darwin") ? "macos" : n.contains("win") ? "windows" : n.contains("linux") ? "linux" : n.replace(' ', '_');
        String a = osArch.toLowerCase(Locale.ROOT);
        String arch = switch (a) {
            case "amd64", "x86_64", "x64" -> "x86_64";
            case "aarch64", "arm64" -> "aarch64";
            default -> a;
        };
        return os + "-" + arch;
    }

    /**
     * The directory under {@link #ROOT} to load {@code file} from, or null if no natives jar has it. A library built per
     * backend is chosen from those ({@link #choose}). One with a single build for every backend (ONNX Runtime's) is
     * under {@code <os>-<arch>/} with no backend, and is used whatever backend is asked for the others, but only when
     * there is no per-backend build of it.
     */
    static String directory(ClassLoader loader, String platform, String file, String requested) {
        List<String> available = available(loader, platform, file);
        if (!available.isEmpty()) return platform + "-" + choose(available, requested, file);
        return loader.getResource(ROOT + platform + "/" + file) != null ? platform : null;
    }

    /**
     * The backends whose build of {@code file} is on the classpath for {@code platform}, in order of preference: the
     * file itself, or a {@code natives.sha256} that lists it.
     */
    static List<String> available(ClassLoader loader, String platform, String file) {
        List<String> found = new ArrayList<>();
        for (String b : BACKENDS) {
            String dir = ROOT + platform + "-" + b + "/";
            if (loader.getResource(dir + file) != null || listed(loader.getResource(dir + NativesArchive.LIST), file)) found.add(b);
        }
        return found;
    }

    /** Whether the {@code natives.sha256} at {@code list} (null: none) lists {@code file}. */
    private static boolean listed(URL list, String file) {
        if (list == null) return false;
        try {
            return NativesArchive.list(read(list)).containsKey(file);
        } catch (IOException e) {
            throw new UnsatisfiedLinkError("Fornax could not read " + list + ": " + e.getMessage());
        }
    }

    private static String read(URL resource) throws IOException {
        URLConnection c = resource.openConnection();
        c.setUseCaches(false);   // a jar file shared through the cache could be closed under another reader
        try (InputStream in = c.getInputStream()) {
            return new String(in.readNBytes(64 << 10), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    /** The backend to load: {@code requested} if given (it must be available), else the most preferred. */
    static String choose(List<String> available, String requested, String file) {
        if (requested == null || requested.isBlank()) return available.getFirst();
        String r = requested.trim().toLowerCase(Locale.ROOT);
        if (!available.contains(r)) throw new UnsatisfiedLinkError("Fornax backend '" + r + "' was asked for (fornax.backend or FORNAX_BACKEND), but the natives on the classpath have "
                + file + " only for " + available + ". Add the fornax-natives jar for " + r + ", or ask for one of those.");
        return r;
    }

    /**
     * Copies {@code resource} to {@code dir/file}, unless the copy there already matches it. A copy matches when the
     * stamp written beside it ({@code file.stamp}: the jar entry's size and CRC) is the resource's. A copy or directory
     * that others could have written to is not one ({@link #makeOurs}). The copy is written to a temporary file and moved into place, so another JVM never sees a part-written library.
     */
    static Path extract(URL resource, Path dir, String file) throws IOException { return extract(resource, dir, file, true); }

    /** {@link #extract}; what is there already isn't kept unless the directories above were {@code ours}. */
    static Path extract(URL resource, Path dir, String file, boolean ours) throws IOException {
        URLConnection c = resource.openConnection();
        c.setUseCaches(false);
        String stamp = stamp(c);
        ours &= makeOurs(dir);
        dir = dir.toRealPath();   // what was checked: a link can be pointed elsewhere
        Path target = dir.resolve(file), stampFile = dir.resolve(file + ".stamp");
        if (ours && ours(target) && ours(stampFile) && Files.readString(stampFile).equals(stamp)) return target;
        Path tmp = Files.createTempFile(dir, file, ".part");
        try {
            try (InputStream in = c.getInputStream()) {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            }
            move(tmp, target);
            Files.writeString(tmp, stamp);
            move(tmp, stampFile);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return target;
    }

    /** One unpacking at a time in this JVM; a file lock keeps other JVMs out ({@link #unpacked}). */
    private static final Object UNPACKING = new Object();

    /**
     * The folder {@code <versioned>/<dir>} holding every library of the natives jar's {@code archive}, unpacked if it
     * isn't there already. What is there is used when it is complete: ours ({@link #makeOurs}), with the jar's
     * {@code natives.sha256} beside libraries of the sizes it lists. That stands in for the stamp {@link #extract}
     * writes; the hashes were checked when the folder was made, and checking 400 MB on every start would cost seconds.
     *
     * <p>Otherwise the archive is unpacked into a temporary folder beside it, every file checked against the list
     * ({@link NativesArchive#unpack}), and the folder renamed into place, so no run ever sees part of one. A file lock
     * beside it keeps two JVMs from doing that at once: the second waits, then finds the first's folder complete.
     */
    static Path unpacked(URL archive, URL list, Path versioned, String dir, boolean ours) throws IOException {
        if (list == null) throw new IOException(dir + " has " + NativesArchive.ARCHIVE + " but no " + NativesArchive.LIST + " to check it against");
        String text = read(list);
        var expected = NativesArchive.list(text);
        Path target = versioned.resolve(dir);
        if (ours && complete(target, text, expected)) return target.toRealPath();
        synchronized (UNPACKING) {
            try (var lockFile = java.nio.channels.FileChannel.open(versioned.resolve("." + dir + ".lock"),
                         java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                lockFile.lock();   // released as the channel closes
                if (ours && complete(target, text, expected)) return target.toRealPath();
                // what a run that died part way left: no one else is unpacking here while this holds the lock
                try (var leftovers = Files.newDirectoryStream(versioned, "." + dir + ".part-*")) {
                    for (Path p : leftovers) deleteTree(p);
                }
                Path tmp = posix(versioned)
                        ? Files.createTempDirectory(versioned, "." + dir + ".part-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                        : Files.createTempDirectory(versioned, "." + dir + ".part-");
                try {
                    URLConnection c = archive.openConnection();
                    c.setUseCaches(false);
                    long start = System.nanoTime();
                    try (InputStream in = c.getInputStream()) {
                        NativesArchive.unpack(in, expected, tmp);
                    } catch (IOException e) {
                        throw new IOException("the natives jar's " + dir + " natives: " + e.getMessage(), e);
                    }
                    if (verbose()) System.err.printf("fornax: unpacked %s natives in %d ms%n", dir, (System.nanoTime() - start) / 1_000_000);
                    try (var out = NativesArchive.create(tmp.resolve(NativesArchive.LIST))) {
                        out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {   // incomplete, or another jar's: out of the way first
                        Path aside = Files.createTempDirectory(versioned, "." + dir + ".part-");
                        Files.move(target, aside.resolve("old"), StandardCopyOption.ATOMIC_MOVE);
                        deleteTree(aside);
                    }
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
                } finally {
                    deleteTree(tmp);
                }
                return target.toRealPath();
            }
        }
    }

    /**
     * Whether {@code target} is a folder of ours holding {@code text} as its {@code natives.sha256}, and each library
     * that lists, of its size.
     */
    private static boolean complete(Path target, String text, java.util.Map<String, NativesArchive.Entry> expected) throws IOException {
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) || !makeOurs(target)) return false;
        Path list = target.resolve(NativesArchive.LIST);
        if (!ours(list) || !Files.readString(list).equals(text)) return false;
        for (var e : expected.values()) {
            Path f = target.resolve(e.name());
            if (!ours(f) || Files.size(f) != e.size()) return false;
        }
        return true;
    }

    private static boolean posix(Path p) { return p.getFileSystem().supportedFileAttributeViews().contains("posix"); }

    /** Deletes {@code p} and what is in it, if it is there; links are deleted, not followed. */
    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> all = Files.walk(p)) {
            for (Path f : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(f);
        }
    }

    private static final Set<PosixFilePermission> OTHERS_WRITE = Set.of(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE);

    /**
     * Makes {@code dir} one that only this user (or root) can put a library in, as what is there is loaded: created
     * 0700, and one of this user's that others could write to is made theirs alone. True if it was so already: what is
     * in it can be trusted. Someone else's is refused.
     */
    static boolean makeOurs(Path dir) throws IOException {
        if (!dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createDirectories(dir);
            return true;   // Windows: %LOCALAPPDATA% is the user's alone
        }
        Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        // a link is its owner's to point elsewhere, so it must be as trusted as the directory it leads to
        for (Path p : List.of(dir, dir.toRealPath())) {
            String owner = Files.readAttributes(p, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS).owner().getName();
            if (!trusted(owner, me(dir))) throw new IOException(p + " belongs to " + owner + ", who could change the libraries Fornax loads from it");
        }
        // nor may others be able to put another directory in its place, or in that of one above it
        for (Path from : List.of(dir.toAbsolutePath().normalize(), dir.toRealPath()))
            for (Path p = from.getParent(); p != null; p = p.getParent())
                if (replaceable(p, me(dir))) throw new IOException(p + " can be changed by others, who could put their own directory in place of " + dir);
        var at = Files.readAttributes(dir, PosixFileAttributes.class);
        if (java.util.Collections.disjoint(at.permissions(), OTHERS_WRITE)) return true;
        var tighter = new HashSet<>(at.permissions());
        tighter.removeAll(OTHERS_WRITE);
        try {
            Files.setPosixFilePermissions(dir, tighter);
        } catch (IOException e) {
            throw new IOException(dir + " can be written to by others, who could change the libraries Fornax loads from it", e);
        }
        return false;
    }

    /** Whether {@code file} is there, a file rather than a link, and only this user's (or root's) to change. */
    private static boolean ours(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!file.getFileSystem().supportedFileAttributeViews().contains("posix")) return true;
        var at = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return trusted(at.owner().getName(), me(file.getParent())) && java.util.Collections.disjoint(at.permissions(), OTHERS_WRITE);
    }

    /**
     * Whether others can rename what is in this directory: it is theirs, or they may write to it and it isn't sticky. A
     * group of its owner's name isn't others: Fedora gives each user one, and with it a home whose directories the group
     * may write to.
     */
    static boolean replaceable(Path dir, String me) throws IOException {
        var at = Files.readAttributes(dir, PosixFileAttributes.class);
        boolean unix = dir.getFileSystem().supportedFileAttributeViews().contains("unix");
        if (!trusted(at.owner().getName(), me) && !(unix && systems(dir) && (int) Files.getAttribute(dir, "unix:uid") == 65534 && unmapped(uidMap()))) return true;
        boolean group = at.permissions().contains(PosixFilePermission.GROUP_WRITE) && !at.group().getName().equals(at.owner().getName());
        if (!group && !at.permissions().contains(PosixFilePermission.OTHERS_WRITE)) return false;
        return !unix || ((int) Files.getAttribute(dir, "unix:mode") & 01000) == 0;
    }

    /** The directories a system has, root's: below them, one may be anybody's. */
    private static final Set<String> SYSTEMS = Set.of("/", "/home", "/tmp", "/var", "/var/tmp", "/var/lib", "/usr", "/run", "/mnt", "/media", "/srv", "/opt");

    static boolean systems(Path dir) throws IOException { return SYSTEMS.contains(dir.toRealPath().toString()); }

    private static String uidMap() {
        try { return Files.readString(Path.of("/proc/self/uid_map")); } catch (IOException e) { return ""; }
    }

    /**
     * Whether 65534 stands for owners this process's user namespace (a rootless container's, a sandbox's) doesn't have,
     * the real root among them, rather than for a user of it: whether no line of its map covers that number.
     */
    static boolean unmapped(String uidMap) {
        if (uidMap.isBlank()) return false;
        for (String line : uidMap.strip().split("\\R")) {
            String[] f = line.strip().split("\\s+");
            try {
                long first = Long.parseLong(f[0]), count = Long.parseLong(f[2]);
                if (65534 >= first && 65534 < first + count) return false;
            } catch (RuntimeException e) { return false; }
        }
        return true;
    }

    /** This user's, or root's, who can do as they like anyway. */
    static boolean trusted(String owner, String me) { return owner.equals(me) || owner.equals("root"); }

    /** This process's user, as the file system names them: user.name may be set to anything, and the directory read-only. */
    private static String me(Path dir) throws IOException {
        for (Path in : new Path[] {dir, Path.of(System.getProperty("java.io.tmpdir"))}) {
            try {
                Path f = Files.createTempFile(in, "fornax", "");
                try { return Files.getOwner(f).getName(); } finally { Files.delete(f); }
            } catch (IOException e) { /* not writable: the next */ }
        }
        return ProcessHandle.current().info().user().orElse(System.getProperty("user.name"));
    }

    /** What identifies a resource's content without reading it: size and CRC in a jar, size and time in a directory. */
    private static String stamp(URLConnection c) throws IOException {
        if (c instanceof JarURLConnection jar) {
            JarEntry e = jar.getJarEntry();
            return e.getSize() + " " + Long.toHexString(e.getCrc());
        }
        return c.getContentLengthLong() + " " + c.getLastModified();
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Where libraries are extracted to, before the version and platform directories. */
    static Path cacheRoot() {
        String dir = setting("fornax.cache.dir", "FORNAX_CACHE_DIR");
        if (dir != null) return absolute("fornax.cache.dir (or FORNAX_CACHE_DIR)", dir);
        String home = System.getProperty("user.home");
        String os = platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        if (os.startsWith("macos-")) return Path.of(home, "Library", "Caches", "fornax");
        if (os.startsWith("windows-")) {
            String local = System.getenv("LOCALAPPDATA");
            return local != null && !local.isBlank() ? Path.of(local, "fornax", "cache") : Path.of(home, "AppData", "Local", "fornax", "cache");
        }
        String xdg = System.getenv("XDG_CACHE_HOME");
        return xdg != null && !xdg.isBlank() && Path.of(xdg).isAbsolute() ? Path.of(xdg, "fornax") : Path.of(home, ".cache", "fornax");
    }

    private static Path absolute(String setting, String path) {
        Path p = Path.of(path);
        if (!p.isAbsolute()) throw new UnsatisfiedLinkError(setting + " is a relative path, " + path
                + ", and libraries are loaded from it: give its full path, such as " + p.toAbsolutePath() + ".");
        return p;
    }

    /** Fornax's version, from fornax-core's jar manifest ("dev" when run from classes, as in Fornax's own build). */
    static String version() {
        String v = BundledNatives.class.getPackage().getImplementationVersion();
        return v != null && !v.isBlank() ? v : "dev";
    }

    static String requestedBackend() { return setting("fornax.backend", "FORNAX_BACKEND"); }

    private static String setting(String property, String env) {
        String v = System.getProperty(property);
        if (v == null || v.isBlank()) v = System.getenv(env);
        return v == null || v.isBlank() ? null : v;
    }

    private static boolean verbose() {
        String v = System.getenv("FORNAX_VERBOSE");
        return v != null && !v.isBlank() && !v.equals("0");
    }

    /**
     * The class loaders a natives jar is looked for in, in order: fornax-core's own, as the natives are its own, so a
     * library is found whatever loader the calling thread has as its context one (a server plugin's, which sees only the
     * plugin API, #1259); then the thread's context loader, for an app server whose webapp loader alone sees the natives
     * jar; then the system loader. Each is listed once.
     */
    static List<ClassLoader> loaders() {
        return loaders(BundledNatives.class.getClassLoader(), Thread.currentThread().getContextClassLoader());
    }

    /** {@link #loaders()}, from {@code own} and {@code context} (either null for none). */
    static List<ClassLoader> loaders(ClassLoader own, ClassLoader context) {
        List<ClassLoader> all = new ArrayList<>(3);
        for (ClassLoader l : new ClassLoader[] {own, context, ClassLoader.getSystemClassLoader()})
            if (l != null && !all.contains(l)) all.add(l);
        return all;
    }

    /**
     * The first of {@code loaders} that {@code has} what is looked for, or null. One lookup then takes every resource
     * (the list and each file) from that loader alone, never some from one loader and some from another, as
     * {@link #find} does from the loader {@link #natives} picks.
     */
    static ClassLoader first(List<ClassLoader> loaders, java.util.function.Predicate<ClassLoader> has) {
        for (ClassLoader l : loaders) if (has.test(l)) return l;
        return null;
    }
}
