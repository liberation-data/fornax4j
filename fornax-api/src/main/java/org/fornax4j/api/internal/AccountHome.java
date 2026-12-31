package org.fornax4j.api.internal;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

/**
 * The account's home directory, from the OS's record of it, never from {@code HOME}, {@code USERPROFILE} or the
 * {@code user.home} system property, all of which
 * the process that starts a JVM (a sandbox, a launcher, a test) sets as it likes. The shared server's places
 * ({@link org.fornax4j.api.SharedLocations}) and the install record are found from these, so that every app on the
 * account finds the same ones (#1261).
 *
 * <ul>
 *   <li>Linux, macOS and the BSDs: {@code getpwuid_r(getuid())}'s {@code pw_dir}, the account's passwd entry.</li>
 *   <li>Windows: {@code SHGetKnownFolderPath} for {@code FOLDERID_Profile} (as the JDK has {@code user.home}, but
 *       without its {@code -Duser.home} override).</li>
 * </ul>
 *
 * It is looked up once, when first asked for, and only then: never at a class's initialisation, so an app that names
 * its own data directory never makes the call. A lookup that fails is an {@link Unknown}, naming why; there is no
 * fallback to the variables, which would be the very thing this is here to avoid.
 *
 * <p>The calls are restricted methods of the FFM API: a JVM run without {@code --enable-native-access} for the code
 * that holds this class (its jar's module, or {@code ALL-UNNAMED} on the class path) prints the JDK's warning, once,
 * and goes on; one run with {@code --illegal-native-access=deny} refuses them, an {@link Unknown} here that says so.
 *
 * <p>For Fornax4j's own tests, which can't write in the real account's home, a {@link Source} found by
 * {@link ServiceLoader} may give the home in place of the OS, and a folder in place of {@code /} for the launchers
 * installed for all users ({@link #systemRoot}), so that no test runs the machine's own. Only the tests' sources declare one (a provider and its
 * {@code META-INF/services} file under {@code src/test}); the build fails a published jar or distribution that holds
 * either (scripts/PublishedJars.java). There is no system property or environment variable for it.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class AccountHome {
    private AccountHome() {}

    /**
     * A stand-in for the OS's record of the account's home, for Fornax4j's own tests only: looked up with
     * {@link ServiceLoader} from this class's loader, the first that gives a home winning. No published jar declares
     * one.
     */
    public interface Source {
        /** The account's home, a full path; or null to leave it to the next source, or to the OS. */
        String home();

        /**
         * A folder that stands in for {@code /} where a launcher installed for all users is looked for
         * ({@code /usr/bin/fornax}, say), so that a test on a machine with one installed doesn't run it; or null to
         * leave it to the next source, or to the real places.
         */
        default String systemRoot() { return null; }
    }

    /**
     * Why the account's home couldn't be had. An {@link IllegalStateException}, as a shared server's
     * config that isn't taken is, so each caller treats the two alike: a failure only where the data directory could
     * be the shared one, and a warning for a server of an app's own (a container's uid with no passwd entry, say).
     */
    public static final class Unknown extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        /** One that says {@code message}, for {@code cause} (null for none). Public for Fornax's own modules' tests. */
        public Unknown(String message, Throwable cause) { super(message, cause); }
    }

    private static volatile String home;

    /**
     * The account's home directory, looked up on the first call.
     *
     * @throws Unknown when the OS's record of it can't be read
     */
    public static String home() {
        String h = home;
        if (h == null) home = h = find(System.getProperty("os.name", ""), sources(), REAL);
        return h;
    }

    /**
     * The folder a {@link Source} puts in place of {@code /} for the launchers installed for all users, or null for
     * the real places: the first that gives one, as for {@link #home()}. No published jar declares a source, so outside
     * Fornax4j's own tests it is always null.
     */
    public static String systemRoot() {
        for (Source source : sources()) {
            String root = source.systemRoot();
            if (root != null) return root;
        }
        return null;
    }

    /** The OS's calls, apart so that a test can say what each OS's would return. */
    interface Lookups {
        /** {@code pw_dir} of this process's user's passwd entry, its offset in {@code struct passwd} given. */
        String passwdHome(long pwDirOffset);

        /** The known folder with this GUID (its 16 bytes as {@link Windows#guid} lays them out). */
        String knownFolder(byte[] guid);
    }

    static final Lookups REAL = new Lookups() {
        @Override public String passwdHome(long pwDirOffset) { return Posix.home(pwDirOffset); }
        @Override public String knownFolder(byte[] guid) { return Windows.knownFolder(guid); }
    };

    /** The {@link Source}s declared to {@link ServiceLoader}: the tests' alone, and none in a published jar. */
    private static Iterable<Source> sources() {
        return ServiceLoader.load(Source.class, AccountHome.class.getClassLoader());
    }

    /** {@link #home()} on {@code osName}, with the {@code sources} and the OS's calls given. */
    static String find(String osName, Iterable<Source> sources, Lookups calls) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        boolean windows = os.startsWith("windows");
        try {
            for (Source source : sources) {
                String given = source.home();
                if (given != null) return checked(given, windows);
            }
        } catch (ServiceConfigurationError | RuntimeException e) {
            throw unknown("this account's home directory", e);
        }
        try {
            if (os.startsWith("windows")) return checked(calls.knownFolder(Windows.PROFILE), true);
            return checked(calls.passwdHome(pwDirOffset(os)), false);
        } catch (Unknown e) {
            throw e;
        } catch (RuntimeException e) {
            throw unknown("this account's home directory", e);
        }
    }

    /**
     * Where {@code pw_dir} is in {@code struct passwd} on 64-bit {@code os}: after {@code pw_name},
     * {@code pw_passwd}, {@code pw_uid}, {@code pw_gid} and {@code pw_gecos} on Linux (glibc and musl alike); after
     * those and {@code pw_change}, {@code pw_class} on macOS and the BSDs.
     */
    static long pwDirOffset(String os) {
        if (os.startsWith("linux")) return 32;
        if (os.startsWith("mac") || os.contains("bsd")) return 48;
        throw new UnsupportedOperationException("no passwd layout known for " + os);
    }

    /** {@code dir} if it is a full path ({@code C:\...} or {@code \\server\...} on Windows), else the failure. */
    private static String checked(String dir, boolean windows) {
        boolean full = dir != null && (windows ? WINDOWS_FULL.matcher(dir).lookingAt() : dir.startsWith("/"));
        if (!full)
            throw new IllegalStateException("the OS gave " + (dir == null || dir.isEmpty() ? "none" : dir + ", not a full path"));
        return dir;
    }

    private static final java.util.regex.Pattern WINDOWS_FULL = java.util.regex.Pattern.compile("[A-Za-z]:\\\\|\\\\\\\\");

    private static Unknown unknown(String what, Throwable e) {
        String why = e instanceof IllegalCallerException ? denied(Runtime.version().feature())
                : e.getMessage() == null ? e.toString() : e.getMessage();
        return new Unknown("can't find " + what + " from the OS's record of this account: " + why, e);
    }

    /**
     * Why native access is denied, and what to run instead, on a JDK of {@code feature}: {@code --illegal-native-access}
     * is named only from JDK 24, which has it; on 22 and 23 access is denied by an {@code --enable-native-access} that
     * names other modules (#1273).
     */
    static String denied(int feature) {
        return "native access is denied (run Java with --enable-native-access=ALL-UNNAMED, or the module that has "
                + "fornax-api" + (feature >= 24 ? ", in place of --illegal-native-access=deny)" : ")");
    }

    /** {@code getpwuid_r(getuid())}. A class of its own so that only a lookup loads it. */
    private static final class Posix {
        /** {@code ERANGE} on Linux, macOS and the BSDs: the buffer is too small. */
        private static final int ERANGE = 34;
        /** Room for any {@code struct passwd} (48 bytes on Linux, 72 on macOS). */
        private static final long PASSWD_BYTES = 128;

        static String home(long pwDirOffset) {
            Linker linker = Linker.nativeLinker();
            SymbolLookup libc = linker.defaultLookup();
            MethodHandle getuid = linker.downcallHandle(libc.find("getuid").orElseThrow(
                    () -> new IllegalStateException("no getuid")), FunctionDescriptor.of(JAVA_INT));
            // int getpwuid_r(uid_t uid, struct passwd *pwd, char *buf, size_t buflen, struct passwd **result)
            MethodHandle getpwuid = linker.downcallHandle(libc.find("getpwuid_r").orElseThrow(
                    () -> new IllegalStateException("no getpwuid_r")),
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS));
            try (Arena a = Arena.ofConfined()) {
                int uid = (int) getuid.invokeExact();
                for (long size = 4096; size <= 1 << 20; size *= 4) {
                    MemorySegment pwd = a.allocate(PASSWD_BYTES, 8), buf = a.allocate(size), result = a.allocate(ADDRESS);
                    int err = (int) getpwuid.invokeExact(uid, pwd, buf, size, result);
                    if (err == ERANGE) continue;
                    if (err != 0) throw new IllegalStateException("getpwuid_r failed for uid " + Integer.toUnsignedString(uid)
                            + " with error " + err);
                    if (result.get(ADDRESS, 0).equals(MemorySegment.NULL))
                        throw new IllegalStateException("there is no passwd entry for uid " + Integer.toUnsignedString(uid));
                    MemorySegment dir = pwd.get(ADDRESS, pwDirOffset);
                    if (dir.equals(MemorySegment.NULL)) return null;
                    return dir.reinterpret(size).getString(0, StandardCharsets.UTF_8);
                }
                throw new IllegalStateException("the passwd entry for uid " + Integer.toUnsignedString(uid) + " is over 1 MiB");
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** {@code SHGetKnownFolderPath}. A class of its own so that only a lookup on Windows loads shell32. */
    static final class Windows {
        /** {@code FOLDERID_Profile}, {@code {5E6C858F-0E22-4760-9AFE-EA3317B67173}}. */
        static final byte[] PROFILE = guid(0x5E6C858F, (short) 0x0E22, (short) 0x4760,
                new byte[] {(byte) 0x9A, (byte) 0xFE, (byte) 0xEA, 0x33, 0x17, (byte) 0xB6, 0x71, 0x73});

        /**
         * {@code FOLDERID_ProgramData}, {@code {62AB5D82-FDC1-4DC3-A9DD-070D1D495D97}}: the machine's, for its
         * machine-wide files ({@link WindowsOwnership#programData}).
         */
        static final byte[] PROGRAM_DATA = guid(0x62AB5D82, (short) 0xFDC1, (short) 0x4DC3,
                new byte[] {(byte) 0xA9, (byte) 0xDD, 0x07, 0x0D, 0x1D, 0x49, 0x5D, (byte) 0x97});

        /** A GUID's 16 bytes as Windows has them in memory: {@code Data1..3} little-endian, then {@code Data4}. */
        static byte[] guid(int data1, short data2, short data3, byte[] data4) {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment g = a.allocate(16, 4);
                g.set(JAVA_INT.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN), 0, data1);
                g.set(JAVA_SHORT.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN), 4, data2);
                g.set(JAVA_SHORT.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN), 6, data3);
                MemorySegment.copy(data4, 0, g, JAVA_BYTE, 8, 8);
                return g.toArray(JAVA_BYTE);
            }
        }

        static String knownFolder(byte[] guid) {
            Linker linker = Linker.nativeLinker();
            Arena global = Arena.global();
            // HRESULT SHGetKnownFolderPath(REFKNOWNFOLDERID rfid, DWORD dwFlags, HANDLE hToken, PWSTR *ppszPath)
            MethodHandle get = linker.downcallHandle(SymbolLookup.libraryLookup("shell32", global).find("SHGetKnownFolderPath")
                    .orElseThrow(() -> new IllegalStateException("no SHGetKnownFolderPath")),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
            MethodHandle free = linker.downcallHandle(SymbolLookup.libraryLookup("ole32", global).find("CoTaskMemFree")
                    .orElseThrow(() -> new IllegalStateException("no CoTaskMemFree")), FunctionDescriptor.ofVoid(ADDRESS));
            try (Arena a = Arena.ofConfined()) {
                MemorySegment id = a.allocate(16, 4), out = a.allocate(ADDRESS);
                MemorySegment.copy(guid, 0, id, JAVA_BYTE, 0, 16);
                // hToken NULL: this process's user; the path is freed with CoTaskMemFree, failed or not
                int hr = (int) get.invokeExact(id, 0, MemorySegment.NULL, out);
                MemorySegment path = out.get(ADDRESS, 0);
                try {
                    if (hr != 0) throw new IllegalStateException("SHGetKnownFolderPath failed with HRESULT 0x"
                            + Integer.toHexString(hr));
                    // a path is at most 32767 UTF-16 units, and NUL-terminated
                    return path.reinterpret(2L * 32768).getString(0, StandardCharsets.UTF_16LE);
                } finally {
                    free.invokeExact(path);
                }
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
