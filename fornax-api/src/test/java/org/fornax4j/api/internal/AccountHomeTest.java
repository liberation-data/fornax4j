package org.fornax4j.api.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The account's home from the OS (#1261): which call each OS makes, that the real one on Linux is the passwd entry's,
 * and that a JVM that denies native access is told why, with no fallback, and isn't asked at all when nothing needs it.
 */
class AccountHomeTest {
    /** The calls a test says, recording which was made. */
    static final class Calls implements AccountHome.Lookups {
        final List<String> made = new ArrayList<>();
        final String home;

        Calls(String home) { this.home = home; }

        @Override public String passwdHome(long pwDirOffset) {
            made.add("passwd@" + pwDirOffset);
            return home;
        }

        @Override public String knownFolder(byte[] guid) {
            made.add(java.util.Arrays.equals(guid, AccountHome.Windows.PROFILE) ? "Profile" : "other");
            return home;
        }
    }

    @Test void eachOsAsksItsOwnRecord() {
        var linux = new Calls("/home/jb");
        assertEquals("/home/jb", AccountHome.find("Linux", List.of(), linux));
        assertEquals(List.of("passwd@32"), linux.made);

        var mac = new Calls("/Users/jb");
        assertEquals("/Users/jb", AccountHome.find("Mac OS X", List.of(), mac));
        assertEquals(List.of("passwd@48"), mac.made, "macOS's struct passwd has pw_change and pw_class before pw_dir");

        var bsd = new Calls("/home/jb");
        AccountHome.find("FreeBSD", List.of(), bsd);
        assertEquals(List.of("passwd@48"), bsd.made);

        var windows = new Calls("C:\\Users\\jb");
        assertEquals("C:\\Users\\jb", AccountHome.find("Windows 11", List.of(), windows));
        assertEquals(List.of("Profile"), windows.made, "FOLDERID_Profile, as the JDK has user.home");
    }

    /** No fallback: a home the OS doesn't give, or gives as no full path, is an error that says so. */
    @Test void aHomeTheOsDoesntGiveIsAnError() {
        var none = assertThrows(AccountHome.Unknown.class, () -> AccountHome.find("Linux", List.of(), new Calls(null)));
        assertTrue(none.getMessage().startsWith("can't find this account's home directory from the OS's record of this "
                + "account: the OS gave none"), none.getMessage());
        var relative = assertThrows(AccountHome.Unknown.class, () -> AccountHome.find("Linux", List.of(), new Calls("jb")));
        assertTrue(relative.getMessage().endsWith("the OS gave jb, not a full path"), relative.getMessage());
        var failed = assertThrows(AccountHome.Unknown.class, () -> AccountHome.find("Linux", List.of(), new AccountHome.Lookups() {
            @Override public String passwdHome(long offset) { throw new IllegalStateException("there is no passwd entry for uid 4242"); }
            @Override public String knownFolder(byte[] guid) { throw new AssertionError(); }
        }));
        assertTrue(failed.getMessage().endsWith(": there is no passwd entry for uid 4242"), failed.getMessage());
        var denied = assertThrows(AccountHome.Unknown.class, () -> AccountHome.find("Linux", List.of(), new AccountHome.Lookups() {
            @Override public String passwdHome(long offset) { throw new IllegalCallerException("Illegal native access"); }
            @Override public String knownFolder(byte[] guid) { throw new AssertionError(); }
        }));
        assertTrue(denied.getMessage().contains("native access is denied (run Java with --enable-native-access="),
                denied.getMessage());
        assertThrows(AccountHome.Unknown.class, () -> AccountHome.find("Plan 9", List.of(), new Calls("/usr/jb")),
                "no passwd layout known: an error, not a guess");
    }

    /**
     * A {@link AccountHome.Source} (the tests' alone) gives the home in place of the OS: the first that gives one, a
     * full path only; one that gives none leaves it to the next, then the OS.
     */
    @Test void aSourceStandsInForTheOs() {
        var calls = new Calls("/home/jb");
        AccountHome.Source none = () -> null, fake = () -> "/tmp/account", other = () -> "/tmp/other";
        assertEquals("/tmp/account", AccountHome.find("Linux", List.of(none, fake, other), calls));
        assertEquals(List.of(), calls.made, "the OS isn't asked");
        assertEquals("/home/jb", AccountHome.find("Linux", List.of(none), calls));
        assertEquals(List.of("passwd@32"), calls.made);
        var relative = assertThrows(AccountHome.Unknown.class,
                () -> AccountHome.find("Linux", List.<AccountHome.Source>of(() -> "account"), calls));
        assertTrue(relative.getMessage().endsWith("the OS gave account, not a full path"), relative.getMessage());
        assertEquals("C:\\Users\\t", AccountHome.find("Windows 11", List.<AccountHome.Source>of(() -> "C:\\Users\\t"), calls));
    }

    /**
     * No published jar declares a Source. These tests' JVM has one, {@link TestSystemRoot}, which gives no home, so the
     * real lookup is the OS's; it gives only a folder in place of {@code /} for the launchers installed for all users.
     */
    @Test void thisModulesTestsLeaveTheHomeToTheOs() {
        for (AccountHome.Source s : java.util.ServiceLoader.load(AccountHome.Source.class)) {
            assertInstanceOf(TestSystemRoot.class, s);
            assertNull(s.home());
        }
        assertEquals(TestSystemRoot.ROOT.toString(), AccountHome.systemRoot());
    }

    /** A GUID as Windows lays it out in memory: Data1, Data2 and Data3 little-endian, then Data4's bytes. */
    @Test void knownFolderIdsAreLaidOutAsWindowsHasThem() {
        // {5E6C858F-0E22-4760-9AFE-EA3317B67173}
        assertArrayEquals(bytes(0x8F, 0x85, 0x6C, 0x5E, 0x22, 0x0E, 0x60, 0x47, 0x9A, 0xFE, 0xEA, 0x33, 0x17, 0xB6, 0x71, 0x73),
                AccountHome.Windows.PROFILE);
        // {62AB5D82-FDC1-4DC3-A9DD-070D1D495D97}, FOLDERID_ProgramData
        assertArrayEquals(bytes(0x82, 0x5D, 0xAB, 0x62, 0xC1, 0xFD, 0xC3, 0x4D, 0xA9, 0xDD, 0x07, 0x0D, 0x1D, 0x49, 0x5D, 0x97),
                AccountHome.Windows.PROGRAM_DATA);
    }

    /** The real call on Linux: the passwd entry's home, as getent prints it, whatever HOME or user.home say. */
    @Test @EnabledOnOs(OS.LINUX)
    void onLinuxItIsThePasswdEntrysHome() throws Exception {
        String user = run("id", "-un").strip();
        String entry = run("getent", "passwd", user).strip();
        String[] fields = entry.split(":", -1);
        assertEquals(7, fields.length, entry);
        assertEquals(fields[5], AccountHome.find("Linux", List.of(), AccountHome.REAL));
    }

    /** The flag that denies native access is named only on a JDK that has it: 24 and later (#1273). */
    @Test void deniedNativeAccessNamesTheFlagOnlyWhereItIs() {
        for (int feature : new int[] {22, 23}) {
            assertFalse(AccountHome.denied(feature).contains("--illegal-native-access"), AccountHome.denied(feature));
            assertTrue(AccountHome.denied(feature).contains("--enable-native-access=ALL-UNNAMED"));
        }
        for (int feature : new int[] {24, 25})
            assertTrue(AccountHome.denied(feature).endsWith(", in place of --illegal-native-access=deny)"),
                    AccountHome.denied(feature));
    }

    /**
     * A JVM that denies native access: what needs no shared place (FORNAX_DATA_DIR named) works without the call, and
     * one that does is told why, never given HOME's.
     */
    @Test @EnabledOnOs({OS.LINUX, OS.MAC})
    void deniedNativeAccessIsSaidAndAskedOnlyWhenNeeded() throws Exception {
        // --illegal-native-access is JDK 24's; before it a JVM can't deny native access, only warn, and refuses the flag
        org.junit.jupiter.api.Assumptions.assumeTrue(Runtime.version().feature() >= 24,
                "a JVM before 24 has no --illegal-native-access");
        var pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--illegal-native-access=deny", "-cp", System.getProperty("java.class.path"), Denied.class.getName());
        pb.environment().put("FORNAX_DATA_DIR", "/srv/own");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("own: /srv/own\n"), out);
        assertTrue(out.contains("shared: can't find this account's home directory from the OS's record of this account: "
                + "native access is denied"), out);
        assertFalse(out.contains("WARNING: A restricted method"), out);
    }

    /** {@link #deniedNativeAccessIsSaidAndAskedOnlyWhenNeeded}'s JVM. */
    public static final class Denied {
        public static void main(String[] args) {
            System.out.println("own: " + org.fornax4j.api.ServerDiscovery.dataDir());
            try {
                System.out.println("shared: " + org.fornax4j.api.SharedLocations.resolve().dataDir());
            } catch (AccountHome.Unknown e) {
                System.out.println("shared: " + e.getMessage());
            }
        }
    }

    private static byte[] bytes(int... b) {
        byte[] out = new byte[b.length];
        for (int i = 0; i < b.length; i++) out[i] = (byte) b[i];
        return out;
    }

    private static String run(String... cmd) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), out);
        return out;
    }
}
