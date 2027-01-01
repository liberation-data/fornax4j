package org.fornax4j.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * website/public/install.sh (fornax4j.org/install.sh), run with sh against this build's distZip laid out as a release
 * lays it out (fornax-cli-&lt;version&gt;-&lt;platform&gt;.zip and SHA256SUMS, which lists the docs zip too), read
 * through FORNAX_DIST_URL=file://..., into a throwaway HOME.
 */
@DisabledOnOs(OS.WINDOWS)
class InstallScriptTest {
    static final String VERSION = System.getProperty("fornax.cli.version", "dev");
    static final List<String> PLATFORMS = List.of("linux-x86_64-vulkan", "macos-aarch64-metal");
    static final Path ZIP =
            Path.of(System.getProperty("fornax.cli.distZip", "build/distributions/fornax-cli-" + VERSION + ".zip"));

    @TempDir Path tmp;
    Path home;
    Path dist;
    /**
     * The shell install() runs the script with, and its options ("bash --posix"); with -s last ("zsh -s"), the script
     * goes to it on stdin, as it does from curl ... | zsh.
     */
    String shell = "sh";
    /** The folder install() runs the script in; null for this test's own. */
    Path dir;
    /**
     * The account's home as the user database has it, which install.sh installs under whatever HOME says (#1261):
     * getent and dscl stood in for, first on PATH ({@link #accountDatabase}); null for HOME's own, as on a machine
     * where the two agree; {@link #NO_ACCOUNT} for a user database with no entry for this user.
     */
    Path account;
    static final Path NO_ACCOUNT = Path.of("/nonexistent-account");

    /**
     * A folder, outside the home, of stand-ins for getent and dscl that give {@link #account} (else {@link #home}) as
     * this user's home, as each prints it; none when {@link #NO_ACCOUNT}.
     */
    Path accountDatabase() throws Exception {
        Path at = account == null ? home : account;
        Path db = tmp.resolve("account-db");
        if (at.equals(NO_ACCOUNT)) {
            script(db.resolve("getent"), "exit 2\n");
            script(db.resolve("dscl"), "echo 'No such key: NFSHomeDirectory' >&2; exit 1\n");
        } else {
            script(db.resolve("getent"), "[ \"$1\" = passwd ] && [ \"$2\" = \"$(id -un)\" ] || exit 2\n"
                    + "echo \"$2:x:1000:1000:A User:" + at + ":/bin/sh\"\n");
            script(db.resolve("dscl"), "[ \"$1 $2 $4\" = \"/Search -read NFSHomeDirectory\" ] || exit 1\n"
                    + "echo 'NFSHomeDirectory: " + at + "'\n");
        }
        return db;
    }

    record Run(int code, String output) {}

    @BeforeEach
    void release() throws Exception {
        home = Files.createDirectories(tmp.resolve("home"));
        dist = Files.createDirectories(tmp.resolve("release"));
        publish(ZIP);
    }

    /** Puts zip in the release under each platform's name, so a test runs on either kind of machine the script supports. */
    void publish(Path zip) throws Exception {
        StringBuilder sums = new StringBuilder();
        for (String platform : PLATFORMS) {
            String name = "fornax-cli-" + VERSION + "-" + platform + ".zip";
            Files.copy(zip, dist.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            sums.append(sha256(zip)).append("  ").append(name).append('\n');
        }
        // A release's SHA256SUMS lists its docs zip too (RELEASING.md), which is no download for install.sh
        sums.append("0".repeat(64)).append("  fornax4j-docs-").append(VERSION).append(".zip\n");
        Files.writeString(dist.resolve("SHA256SUMS"), sums);
    }

    /** An executable shell script at file, to stand in for a command (java, uname, fornax). */
    static Path script(Path file, String body) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "#!/bin/sh\n" + body);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
        return file;
    }

    /** What is in folder: in the data folder after a refused install, nothing (no version, no work folder). */
    List<Path> leftIn(Path folder) throws Exception {
        try (Stream<Path> files = Files.list(folder)) { return files.toList(); }
    }

    Run install(Map<String, String> env) throws Exception {
        return install(Path.of(System.getProperty("fornax.install.script", "../website/public/install.sh")), env);
    }

    Run install(Path script, Map<String, String> env) throws Exception {
        boolean piped = shell.endsWith(" -s");
        List<String> command = new ArrayList<>(List.of(shell.split(" ")));
        if (!piped) command.add(script.toString());
        var pb = new ProcessBuilder(command).redirectErrorStream(true);
        if (dir != null) pb.directory(dir.toFile());
        Map<String, String> e = pb.environment();
        for (String v : List.of("FORNAX_JAVA", "FORNAX_HOME", "FORNAX_BIN_DIR", "FORNAX_VERSION", "XDG_DATA_HOME",
                "VK_DRIVER_FILES", "VK_ICD_FILENAMES", "VK_ADD_DRIVER_FILES", "XDG_CONFIG_HOME", "XDG_DATA_DIRS",
                "XDG_CONFIG_DIRS", "FORNAX_TEST_ROOT", "FORNAX_TEST_JAVA_HOME", "FORNAX_TEST_JAVA_STUB", "FORNAX_DATA_DIR", "HF_HOME", "HF_HUB_CACHE"))
            e.remove(v);
        e.put("HOME", home.toString());
        e.put("JAVA_HOME", Path.of(LauncherTest.java()).getParent().getParent().toString());
        e.put("FORNAX_DIST_URL", "file://" + dist);
        // A stand-in for the Mac's java_home that finds nothing, so no test reaches the machine's real Javas
        e.put("FORNAX_TEST_JAVA_HOME", script(tmp.resolve("no-java-home/java_home"), "exit 1\n").toString());
        e.putAll(env);
        e.put("PATH", accountDatabase() + ":" + e.getOrDefault("PATH", System.getenv("PATH")));
        Process p = pb.start();
        // fed beside the read below, as curl feeds it: a pipe may hold less than the script (16 KiB at first on macOS),
        // and a shell that stops early leaves the rest unread, as curl's
        var stdin = p.getOutputStream();
        if (!piped) stdin.close();
        else Thread.startVirtualThread(() -> {
            try (stdin) { Files.copy(script, stdin); } catch (IOException ignored) {}
        });
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Run(p.waitFor(), out);
    }

    Run install() throws Exception { return install(Map.of()); }

    /** install(env) on Linux: uname stood in for, first on PATH (before any PATH env gives), so a Mac runs it too. */
    Run installOnLinux(Map<String, String> env) throws Exception {
        Path fake = script(tmp.resolve("linux/uname"), "case \"$1\" in -s) echo Linux ;; -m) echo x86_64 ;; esac\n")
                .getParent();
        Map<String, String> e = new HashMap<>(env);
        e.put("PATH", fake + ":" + env.getOrDefault("PATH", System.getenv("PATH")));
        return install(e);
    }

    Run installOnLinux() throws Exception { return installOnLinux(Map.of()); }

    /** Runs the script with zsh from here on, as a user may; skips the test where there's no zsh, but fails on CI. */
    void withZsh() {
        assumeTrue(shellThere("zsh"), "no zsh on PATH");
        shell = "zsh";
    }

    /**
     * Whether the shell command is on PATH, for a test to skip it where it isn't; with FORNAX_TEST_ALL_SHELLS set (as
     * ci.yml sets it) it fails instead, so a shell CI no longer installs can't go untested unseen.
     */
    static boolean shellThere(String command) { return shellThere(command, true); }

    /**
     * {@link #shellThere(String)}, failing where FORNAX_TEST_ALL_SHELLS asks for every shell only when
     * {@code required}: a tool the script may do without (shasum, openssl) is passed over where it isn't.
     */
    static boolean shellThere(String command, boolean required) {
        boolean there =
                Stream.of(System.getenv("PATH").split(":")).anyMatch(d -> Files.isExecutable(Path.of(d, command)));
        if (required && System.getenv("FORNAX_TEST_ALL_SHELLS") != null)
            assertTrue(there, "no " + command + " on PATH, which FORNAX_TEST_ALL_SHELLS asks for");
        return there;
    }

    Path link() { return home.resolve(".local/bin/fornax"); }

    Path data() { return home.resolve(".local/share/fornax"); }

    @Test
    void installsChecksAndLinksAndEditsNoStartupFile() throws Exception {
        Run r = install();
        assertEquals(0, r.code(), r.output());
        assertTrue(r.output().contains("as SHA256SUMS says"), r.output());
        assertTrue(Files.isSymbolicLink(link()), r.output());
        assertEquals(data().toRealPath().resolve("current/bin/fornax"), Files.readSymbolicLink(link()));
        assertEquals(Path.of("fornax-cli-" + VERSION), Files.readSymbolicLink(data().resolve("current")));
        assertTrue(r.output().contains("Java:    "), r.output());

        // ~/.local/bin isn't on this PATH: the line to add is printed, and no startup file is written
        assertTrue(r.output().contains("export PATH=\"$HOME/.local/bin:$PATH\""), r.output());
        try (Stream<Path> files = Files.list(home)) {
            assertEquals(List.of(home.resolve(".local")), files.toList());
        }
        try (Stream<Path> files = Files.list(data())) {
            assertFalse(files.anyMatch(f -> f.getFileName().toString().startsWith(".install.")), "work folder left behind");
        }

        var pb = new ProcessBuilder(link().toString(), "--version").redirectErrorStream(true);
        pb.environment().put("JAVA_HOME", Path.of(LauncherTest.java()).getParent().getParent().toString());
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
        assertEquals("fornax " + VERSION, out.strip());
    }

    @Test
    void runAgainReplacesItAndDeletesEarlierVersions() throws Exception {
        assertEquals(0, install().code());
        Path older = Files.createDirectories(data().resolve("fornax-cli-0.0.1/bin"));
        Run r = install(Map.of("FORNAX_VERSION", "v" + VERSION));
        assertEquals(0, r.code(), r.output());
        assertFalse(Files.exists(older), "the earlier version is still there");
        assertTrue(Files.isRegularFile(data().resolve("current/lib/fornax-cli-" + VERSION + ".jar")));
    }

    /** The install record (#1189) in folder, as JSON, after checking it is a file others may read but not write. */
    static Map<String, Object> record(Path folder) throws Exception {
        Path file = folder.resolve("install.json");
        assertTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), "no install record in " + folder);
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        return org.fornax4j.api.internal.Json.map(org.fornax4j.api.internal.Json.parse(Files.readString(file)));
    }

    /**
     * It records the install: format 1, the installed version's own launcher by its real path (never current, which
     * the next update swaps), the version, install.sh, and when; no compatibility line, which readers compute. 0644, as
     * nothing in it is secret; written by a rename, so no temporary file is left. Fornax4j's own reader takes it, in
     * every shell the script runs in.
     */
    @Test
    void recordsTheInstallForAppsToFind() throws Exception {
        for (String s : SHELLS.stream().filter(s -> shellThere(s.split(" ")[0])).toList()) {
            shell = s;
            Run r = install();
            assertEquals(0, r.code(), s + ": " + r.output());
            Path launcher = data().toRealPath().resolve("fornax-cli-" + VERSION + "/bin/fornax");
            Map<String, Object> rec = record(data());
            assertEquals(List.of("format", "launcher", "version", "installedBy", "installedAt"),
                    List.copyOf(rec.keySet()), s);
            assertEquals(1L, rec.get("format"), s);
            assertEquals(launcher.toString(), rec.get("launcher"), s);
            assertEquals(VERSION, rec.get("version"), s);
            assertEquals("install.sh", rec.get("installedBy"), s);
            java.time.Instant at = java.time.Instant.parse((String) rec.get("installedAt"));
            long minutes = java.time.Duration.between(at, java.time.Instant.now()).toMinutes();
            assertTrue(Math.abs(minutes) < 10, s + ": " + at);
            assertTrue(Files.isExecutable(launcher), s);
            assertFalse(r.output().contains("Recorded in") || r.output().contains("Removed the record"),
                    s + ": without FORNAX_HOME the record is where the versions are, as before: " + r.output());
            var read = org.fornax4j.api.internal.InstallRecord.read(data().resolve("install.json")).orElseThrow();
            assertEquals(launcher, read.launcher(), s);
            assertEquals("install.sh", read.installedBy(), s);
            try (Stream<Path> files = Files.list(data())) {
                assertEquals(List.of(), files.filter(f -> !f.getFileName().toString().matches(
                        "install\\.json|current|fornax-cli-.*")).toList(), s + ": a temporary file left behind");
            }
        }
    }

    /**
     * An update replaces the record with one naming the new version; a refused one leaves the record as it was, along
     * with the install it names. FORNAX_HOME moves the versions, and the record, still in the account's home, names
     * them (#1261).
     */
    @Test
    void anUpdateReplacesTheRecordAndARefusedOneKeepsIt() throws Exception {
        Files.createDirectories(data());
        Files.writeString(data().resolve("install.json"), "{\"format\": 1, \"launcher\": \"/old/bin/fornax\"}");
        assertEquals(0, install().code());
        assertEquals(data().toRealPath().resolve("fornax-cli-" + VERSION + "/bin/fornax").toString(),
                record(data()).get("launcher"));
        String before = Files.readString(data().resolve("install.json"));

        String sums = Files.readString(dist.resolve("SHA256SUMS")).replaceAll("(?m)^[0-9a-f]{64}", "0".repeat(64));
        Files.writeString(dist.resolve("SHA256SUMS"), sums);
        assertEquals(1, install().code());
        assertEquals(before, Files.readString(data().resolve("install.json")));

        Path where = tmp.resolve("opt/fornax");
        Files.writeString(dist.resolve("SHA256SUMS"), sums.replace("0".repeat(64) + "  fornax-cli", sha256(ZIP)
                + "  fornax-cli"));
        Run r = install(Map.of("FORNAX_HOME", where.toString(), "FORNAX_BIN_DIR", tmp.resolve("bin").toString()));
        assertEquals(0, r.code(), r.output());
        assertEquals(where.toRealPath().resolve("fornax-cli-" + VERSION + "/bin/fornax").toString(),
                record(data()).get("launcher"));
        assertFalse(Files.exists(where.resolve("install.json"), LinkOption.NOFOLLOW_LINKS), r.output());
    }

    /**
     * A FORNAX_HOME whose name JSON escapes, or a shell would expand, is recorded as it is, in every shell; one with a
     * control character gets no record, and a warning, as it would need escapes the script doesn't write. A backslash
     * is installed in too (#1202), where sha256sum given the path once escaped the name and refused the download.
     */
    @Test
    void recordsAnInstallHomeOfAnyNameOrNone() throws Exception {
        Path odd = tmp.resolve("a \"quoted\" $HOME `id` back\\slash\\ dir");
        for (String s : SHELLS.stream().filter(s -> shellThere(s.split(" ")[0])).toList()) {
            shell = s;
            Run r = install(Map.of("FORNAX_HOME", odd.toString(), "FORNAX_BIN_DIR", tmp.resolve("bin").toString()));
            assertEquals(0, r.code(), s + ": " + r.output());
            Path launcher = odd.toRealPath().resolve("fornax-cli-" + VERSION + "/bin/fornax");
            assertTrue(r.output().contains("as SHA256SUMS says"), s + ": " + r.output());
            assertEquals(launcher.toString(), record(data()).get("launcher"), s);
            assertTrue(Files.readString(data().resolve("install.json")).contains("back\\\\slash\\\\ dir"),
                    s + ": a backslash isn't escaped as JSON escapes it");
            assertEquals(launcher,
                    org.fornax4j.api.internal.InstallRecord.read(data().resolve("install.json")).orElseThrow().launcher());
            assertFalse(Files.exists(odd.resolve("install.json"), LinkOption.NOFOLLOW_LINKS), s);
        }

        shell = "sh";
        Path control = tmp.resolve("tab\there");
        // a record an earlier install.sh left there is kept when no new one is written: never removed for none
        Path earlier = Files.createDirectories(control).resolve("install.json");
        Files.writeString(earlier, "{}");
        Run r = install(Map.of("FORNAX_HOME", control.toString(), "FORNAX_BIN_DIR", tmp.resolve("bin2").toString()));
        assertEquals(0, r.code(), r.output());
        assertEquals("{}", Files.readString(earlier), r.output());
        assertFalse(r.output().contains("Removed the record"), r.output());
        Files.delete(earlier);
        assertTrue(r.output().contains("wrote no install record, as " + control.toRealPath()), r.output());
        assertFalse(Files.exists(control.resolve("install.json"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.readString(data().resolve("install.json")).contains("tab"), "no record names it");
        assertFalse(r.output().contains("Recorded in"), r.output());
        assertTrue(Files.isExecutable(control.resolve("current/bin/fornax")));
    }

    /**
     * install.sh's install_home, where it writes the versions, InstallRecord.home, where an app looks for them, and
     * where it writes the record, InstallRecord.recordHome, the account's whatever FORNAX_HOME says (#1261), and
     * FornaxHome.root, Fornax4j's own folder as an app has it (#1204), give the same folder for every
     * FORNAX_HOME and XDG_DATA_HOME, in every shell: unset or empty, relative (taken as unset by all three, as an app
     * can't know the folder install.sh was run in), with a space before or after, ~ (which no shell expands in a
     * variable's value), .. or a trailing slash, and both set. Compared as the folder each would use: made, as
     * install.sh's main makes it, and by its real path, so that a .. one resolves and the other keeps is the same
     * folder (XDG_DATA_HOME moves none of them since #1261). Run from the script's own functions, without main.
     * {@code @} is the test's folder; null is unset; HOME, and the account's home the user database gives, are
     * {@code @/home}, and the shell runs in {@code @/cwd}.
     */
    @Test
    void theInstallHomeIsTheOneAppsLookIn() throws Exception {
        String[][] table = {
                {null, null}, {"", ""}, {"", "@/xdg"}, {null, "@/xdg"}, {"@/fx", null}, {"@/fx", "@/xdg"},
                {"fx", null}, {"fx", "@/xdg"}, {"./fx", "xdg"}, {" @/fx", null}, {" @/fx", "@/xdg"}, {"@/fx ", null},
                {" ", "@/xdg"}, {"~", null}, {"~/fx", "@/xdg"}, {"@/a/../fx", null}, {"@/fx/", null},
                {"@/fx//", "@/xdg"}, {null, "xdg"}, {null, "~/.data"}, {null, " @/xdg"}, {null, "@/xdg "},
                {null, "@/xdg/"}, {null, "@/a/../xdg"}, {"@/fx", "xdg"}, {"fx", "xdg"}, {"", "xdg"},
        };
        Path script = tmp.resolve("functions.sh");
        String body = Files.readString(Path.of(System.getProperty("fornax.install.script",
                "../website/public/install.sh")));
        assertTrue(body.endsWith("\nmain \"$@\"\n"), "the script no longer ends by running main");
        Files.writeString(script, body.substring(0, body.length() - "main \"$@\"\n".length()));
        Path cwd = Files.createDirectories(tmp.resolve("cwd"));
        Files.createDirectories(tmp.resolve("a"));
        for (String s : SHELLS.stream().filter(s -> shellThere(s.split(" ")[0])).map(s -> s.replace(" -s", ""))
                .distinct().toList()) {
            for (String[] row : table) {
                String fornaxHome = row[0] == null ? null : row[0].replace("@", tmp.toString());
                String xdg = row[1] == null ? null : row[1].replace("@", tmp.toString());
                String what = s + ": FORNAX_HOME " + (row[0] == null ? "unset" : "\"" + row[0] + "\"")
                        + ", XDG_DATA_HOME " + (row[1] == null ? "unset" : "\"" + row[1] + "\"");
                List<String> command = new ArrayList<>(List.of(s.split(" ")));
                command.addAll(List.of("-c", ". \"$0\"; install_home; mkdir -p \"$home\" && cd \"$home\" && pwd -P"
                        + " && printf '%s\\n' \"$records\"", script.toString()));
                var pb = new ProcessBuilder(command).directory(cwd.toFile());
                Map<String, String> env = pb.environment();
                env.remove("FORNAX_HOME");
                env.remove("XDG_DATA_HOME");
                env.remove("CDPATH");
                env.put("HOME", home.toString());
                env.put("PATH", accountDatabase() + ":" + System.getenv("PATH"));
                if (fornaxHome != null) env.put("FORNAX_HOME", fornaxHome);
                if (xdg != null) env.put("XDG_DATA_HOME", xdg);
                Process p = pb.redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(0, p.waitFor(), what + ": " + out);
                assertTrue(out.endsWith("\n"), what + ": " + out);
                String[] lines = out.substring(0, out.length() - 1).split("\n");
                assertEquals(2, lines.length, what + ": " + out);
                Path shells = Path.of(lines[0]).toRealPath();
                assertEquals(org.fornax4j.api.internal.InstallRecord.recordHome("Linux", home.toString()).orElseThrow(),
                        Path.of(lines[1]), what + ": install.sh writes the record elsewhere than apps look first");

                Map<String, String> vars = new HashMap<>();
                if (fornaxHome != null) vars.put("FORNAX_HOME", fornaxHome);
                if (xdg != null) vars.put("XDG_DATA_HOME", xdg);
                Path javas = org.fornax4j.api.internal.InstallRecord.home(vars::get, "Linux", home.toString())
                        .orElseThrow();
                Path made = Files.createDirectories(javas).toRealPath();
                assertEquals(shells, made, what + ": install.sh writes in " + shells + ", apps look in " + javas);
                Path root = org.fornax4j.hub.FornaxHome.root(null, vars::get, home.toString());
                assertEquals(javas, root, what + ": apps look in " + javas + ", FornaxHome.root is " + root);
            }
        }
    }

    /**
     * install.sh's sha256 gives the bare hash of a file whose path has a backslash (#1202) with each tool it may use:
     * sha256sum, else shasum, else openssl, each made the first there by a has() that hides those before it. Run from
     * the script's own functions, in every shell; a tool not on this machine is passed over.
     */
    @Test
    void theChecksumOfAPathWithABackslashIsTheBareHash() throws Exception {
        Path script = tmp.resolve("functions.sh");
        String body = Files.readString(Path.of(System.getProperty("fornax.install.script",
                "../website/public/install.sh")));
        Files.writeString(script, body.substring(0, body.length() - "main \"$@\"\n".length()));
        Path file = Files.writeString(Files.createDirectories(tmp.resolve("a\\b")).resolve("c\\d.zip"), "zip");
        String want = sha256(file);
        List<String> tools = List.of("sha256sum", "shasum", "openssl");
        for (String s : SHELLS.stream().filter(s -> shellThere(s.split(" ")[0])).map(s -> s.replace(" -s", ""))
                .distinct().toList()) {
            for (int i = 0; i < tools.size(); i++) {
                if (!shellThere(tools.get(i), false)) continue;
                String hidden = String.join(" ", tools.subList(0, i));
                List<String> command = new ArrayList<>(List.of(s.split(" ")));
                command.addAll(List.of("-c", ". \"$0\"; hide=\" $2 \"; has() { case $hide in *\" $1 \"*) return 1 ;;"
                        + " esac; command -v \"$1\" > /dev/null 2>&1; }; sha256 \"$1\"", script.toString(),
                        file.toString(), hidden));
                Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(0, p.waitFor(), s + ", " + tools.get(i) + ": " + out);
                assertEquals(want + "\n", out, s + ", " + tools.get(i));
            }
        }
    }

    /**
     * A FORNAX_HOME that isn't a full path, which install.sh once took under the folder it was run in, is taken as
     * unset, and install.sh says so, as the user asked for another folder; an empty one, or a full path, says nothing.
     */
    @Test
    void anInstallHomeThatIsntAFullPathIsUnsetAndSaysSo() throws Exception {
        dir = Files.createDirectories(tmp.resolve("cwd"));
        Run r = install(Map.of("FORNAX_HOME", "fx"));
        assertEquals(0, r.code(), r.output());
        assertTrue(r.output().contains("FORNAX_HOME isn't a full path (fx), so it is taken as unset: installing in "
                + data()), r.output());
        assertEquals(List.of(), leftIn(dir));
        assertEquals(data().toRealPath().resolve("fornax-cli-" + VERSION + "/bin/fornax").toString(),
                record(data()).get("launcher"));
        for (String quiet : List.of("", data().toString())) {
            Run q = install(Map.of("FORNAX_HOME", quiet));
            assertEquals(0, q.code(), q.output());
            assertFalse(q.output().contains("isn't a full path"), quiet + ": " + q.output());
        }
    }

    /**
     * The record is written only once the version it names is in place: an install that fails putting it there
     * leaves the record as it was.
     */
    @Test
    void theRecordIsWrittenOnlyOnceTheVersionIsInPlace() throws Exception {
        assertEquals(0, install().code());
        String before = Files.readString(data().resolve("install.json"));
        Files.writeString(data().resolve("install.json"), before.replace(VERSION, VERSION + "-old"));
        Files.setPosixFilePermissions(data().resolve("install.json"), PosixFilePermissions.fromString("rw-r--r--"));
        String old = Files.readString(data().resolve("install.json"));
        // an mv that can't put a version in place, and moves anything else
        Path fake = script(tmp.resolve("failing-mv/mv"), "for a in \"$@\"; do last=$a; done\n"
                + "case $last in */fornax-cli-*) exit 1 ;; esac\nexec /bin/mv \"$@\"\n").getParent();
        Run r = install(Map.of("PATH", fake + ":" + System.getenv("PATH")));
        assertNotEquals(0, r.code(), r.output());
        assertEquals(old, Files.readString(data().resolve("install.json")), r.output());
    }

    /**
     * A record that can't be put in place (a full disk, say) fails the install before current is swapped: the
     * version installed before stays current, and the record naming it stays too, so the two never disagree.
     */
    @Test
    void aRecordThatCantBeWrittenFailsTheInstallBeforeTheSwap() throws Exception {
        assertEquals(0, install().code());
        Path old = script(data().resolve("fornax-cli-0.0.1/bin/fornax"), "exit 0\n");
        Files.delete(data().resolve("current"));
        Files.createSymbolicLink(data().resolve("current"), Path.of("fornax-cli-0.0.1"));
        String record = Files.readString(data().resolve("install.json"))
                .replace("fornax-cli-" + VERSION + "/", "fornax-cli-0.0.1/").replace(VERSION, "0.0.1");
        Files.writeString(data().resolve("install.json"), record);
        // an mv that can't put the record in place, and moves anything else
        Path fake = script(tmp.resolve("failing-mv/mv"), "for a in \"$@\"; do last=$a; done\n"
                + "case $last in */install.json) exit 1 ;; esac\nexec /bin/mv \"$@\"\n").getParent();
        Run r = install(Map.of("PATH", fake + ":" + System.getenv("PATH")));
        assertNotEquals(0, r.code(), r.output());
        assertEquals(Path.of("fornax-cli-0.0.1"), Files.readSymbolicLink(data().resolve("current")), r.output());
        assertTrue(Files.isExecutable(old), r.output());
        assertEquals(record, Files.readString(data().resolve("install.json")), r.output());
    }

    @Test
    void refusesAZipThatDoesntMatchItsChecksum() throws Exception {
        String sums = Files.readString(dist.resolve("SHA256SUMS")).replaceAll("(?m)^[0-9a-f]{64}", "0".repeat(64));
        Files.writeString(dist.resolve("SHA256SUMS"), sums);
        Run r = install();
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("not installing it"), r.output());
        assertFalse(Files.exists(link()) || Files.isSymbolicLink(link()));
        assertEquals(List.of(), leftIn(data()), "something was left in " + data());
    }

    @Test
    void refusesAReleaseWithNoSha256Sums() throws Exception {
        Files.delete(dist.resolve("SHA256SUMS"));
        Run r = install();
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("no SHA256SUMS at file://" + dist), r.output());
        assertTrue(r.output().contains("Releases before 0.3.0"), r.output());
        assertEquals(List.of(), leftIn(data()));
    }

    @Test
    void refusesAReleaseWithNoZipForThisPlatform() throws Exception {
        String sums = Files.readString(dist.resolve("SHA256SUMS"));
        for (String platform : PLATFORMS) sums = sums.replace("-" + platform + ".zip", "-windows-x86_64-cuda.zip");
        Files.writeString(dist.resolve("SHA256SUMS"), sums);
        Run r = install();
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("SHA256SUMS lists none"), r.output());
        assertEquals(List.of(), leftIn(data()));
    }

    @Test
    void refusesAZipWithoutTheCommandInIt() throws Exception {
        Path zip = tmp.resolve("no-bin.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("fornax-cli-" + VERSION + "/lib/fornax-cli-" + VERSION + ".jar"));
            out.closeEntry();
        }
        publish(zip);
        Run r = install();
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("doesn't hold fornax-cli-" + VERSION + "/bin/fornax"), r.output());
        assertFalse(Files.exists(link()) || Files.isSymbolicLink(link()));
        assertEquals(List.of(), leftIn(data()));
    }

    @Test
    void refusesACurrentThatIsntALink() throws Exception {
        Files.createDirectories(data().resolve("current"));
        Run r = install();
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("current is there and isn't a link"), r.output());
        assertEquals(List.of(data().resolve("current")), leftIn(data()));
    }

    @Test
    void refusesAnotherVersionThanTheOneAskedFor() throws Exception {
        Run r = install(Map.of("FORNAX_VERSION", "9.9.9"));
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("asked for 9.9.9"), r.output());
    }

    @Test
    void leavesAFornaxItDidntInstallAlone() throws Exception {
        Files.createDirectories(link().getParent());
        Files.writeString(link(), "#!/bin/sh\necho studio\n");
        Run r = install();
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("isn't this script's link"), r.output());
        assertEquals("#!/bin/sh\necho studio\n", Files.readString(link()));
    }

    @Test
    void installsWithTheFoldersGiven() throws Exception {
        Path where = tmp.resolve("opt/fornax");
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Map<String, String> env = new HashMap<>(Map.of("FORNAX_HOME", where.toString(), "FORNAX_BIN_DIR", bin.toString()));
        env.put("PATH", bin + ":" + System.getenv("PATH"));
        Run r = install(env);
        assertEquals(0, r.code(), r.output());
        assertEquals(where.toRealPath().resolve("current/bin/fornax"), Files.readSymbolicLink(bin.resolve("fornax")));
        assertFalse(r.output().contains("export PATH"), r.output());
        // the record alone is in the account's home (#1261), in folders made its user's alone
        try (Stream<Path> all = Files.walk(home.resolve(".local"))) {
            assertEquals(List.of(".local", ".local/share", ".local/share/fornax", ".local/share/fornax/install.json"),
                    all.map(f -> home.relativize(f).toString()).sorted().toList(), r.output());
        }
    }

    /**
     * With FORNAX_HOME=/x (#1261), the versions and current go in /x, and the record in the account's
     * ~/.local/share/fornax, naming /x's launcher, so that apps and the shared server, which read only the account's,
     * find it; the account's folders it makes are its user's alone, whatever the umask, and it says where the record
     * is.
     */
    @Test
    void withFornaxHomeTheRecordIsInTheAccountsHome() throws Exception {
        Path x = tmp.resolve("x"), bin = tmp.resolve("bin");
        Run r = install(Map.of("FORNAX_HOME", x.toString(), "FORNAX_BIN_DIR", bin.toString()));
        assertEquals(0, r.code(), r.output());
        Path launcher = x.toRealPath().resolve("fornax-cli-" + VERSION + "/bin/fornax");
        assertTrue(Files.isExecutable(launcher), r.output());
        assertEquals(Path.of("fornax-cli-" + VERSION), Files.readSymbolicLink(x.resolve("current")));
        assertEquals(launcher.toString(), record(data()).get("launcher"));
        assertEquals(launcher,
                org.fornax4j.api.internal.InstallRecord.read(data().resolve("install.json")).orElseThrow().launcher());
        assertEquals(List.of(), leftIn(x).stream().filter(f -> !f.getFileName().toString().matches(
                "current|fornax-cli-.*")).toList(), "no record, nor a temporary file, in FORNAX_HOME");
        assertEquals(List.of(data().resolve("install.json")), leftIn(data()), "a temporary file left behind");
        for (Path made : List.of(home.resolve(".local"), home.resolve(".local/share"), data()))
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(made)), made.toString());
        assertTrue(r.output().contains("Recorded in " + data().toRealPath().resolve("install.json")), r.output());
        assertFalse(r.output().contains("Removed the record"), r.output());
    }

    /**
     * A record install.sh up to 0.4.8 wrote in FORNAX_HOME is replaced, on the next run, by the account's, which names
     * the version just installed, and removed, so it is never left as the only record; the run says so. An install
     * that fails before the account's record is in place leaves it, with the version it names still current.
     */
    @Test
    void anEarlierRecordInFornaxHomeIsReplacedByTheAccounts() throws Exception {
        Path x = tmp.resolve("x");
        Map<String, String> env = Map.of("FORNAX_HOME", x.toString(), "FORNAX_BIN_DIR", tmp.resolve("bin").toString());
        assertEquals(0, install(env).code());
        // as install.sh up to 0.4.8 left it: the record in FORNAX_HOME, naming an older version there, none in the
        // account's home
        Path old = script(x.resolve("fornax-cli-0.0.1/bin/fornax"), "exit 0\n");
        Files.delete(x.resolve("current"));
        Files.createSymbolicLink(x.resolve("current"), Path.of("fornax-cli-0.0.1"));
        String earlier = Files.readString(data().resolve("install.json"))
                .replace("fornax-cli-" + VERSION + "/", "fornax-cli-0.0.1/").replace(VERSION, "0.0.1");
        Files.delete(data().resolve("install.json"));
        Files.writeString(x.resolve("install.json"), earlier);

        // a run whose account record can't be put in place fails, and leaves the earlier record and version as they were
        Path fake = script(tmp.resolve("failing-mv/mv"), "for a in \"$@\"; do last=$a; done\n"
                + "case $last in */install.json) exit 1 ;; esac\nexec /bin/mv \"$@\"\n").getParent();
        Map<String, String> failing = new HashMap<>(env);
        failing.put("PATH", fake + ":" + System.getenv("PATH"));
        Run f = install(failing);
        assertNotEquals(0, f.code(), f.output());
        assertEquals(earlier, Files.readString(x.resolve("install.json")), f.output());
        assertEquals(Path.of("fornax-cli-0.0.1"), Files.readSymbolicLink(x.resolve("current")), f.output());
        assertTrue(Files.isExecutable(old), f.output());

        Run r = install(env);
        assertEquals(0, r.code(), r.output());
        assertFalse(Files.exists(x.resolve("install.json"), LinkOption.NOFOLLOW_LINKS), r.output());
        assertEquals(x.toRealPath().resolve("fornax-cli-" + VERSION + "/bin/fornax").toString(),
                record(data()).get("launcher"));
        assertFalse(Files.exists(old), "the earlier version is still there");
        assertTrue(r.output().contains("Removed the record an earlier install.sh wrote in " + x.toRealPath()
                + "/install.json: the one above replaces it"), r.output());
    }

    @Test
    void takesABinDirEndingInSlashAsTheOneOnPath() throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Map<String, String> env = new HashMap<>(Map.of("FORNAX_BIN_DIR", bin + "/"));
        env.put("PATH", bin + ":" + System.getenv("PATH"));
        Run r = install(env);
        assertEquals(0, r.code(), r.output());
        assertTrue(r.output().contains("Run: fornax chat"), r.output());
        assertTrue(r.output().contains("linked from " + bin.resolve("fornax") + "\n"), r.output());
    }

    @Test
    void installsTheLatestWhenAskedForLatest() throws Exception {
        Run r = install(Map.of("FORNAX_VERSION", "latest"));
        assertEquals(0, r.code(), r.output());
        assertTrue(r.output().contains("Installed fornax " + VERSION), r.output());
    }

    /** XDG_DATA_HOME no longer moves where it installs (#1261): the account's home does, and nothing is made there. */
    @Test
    void installsUnderTheAccountsHomeWhateverXdgDataHomeSays() throws Exception {
        Path xdg = tmp.resolve("xdg");
        Run r = install(Map.of("XDG_DATA_HOME", xdg.toString()));
        assertEquals(0, r.code(), r.output());
        assertEquals(data().toRealPath().resolve("current/bin/fornax"), Files.readSymbolicLink(link()));
        assertFalse(Files.exists(xdg), "nothing under XDG_DATA_HOME");
        assertFalse(r.output().contains("An earlier fornax"), r.output());
    }

    /** The account's home is the user database's, not HOME: a HOME of a sandbox's gets nothing. */
    @Test
    void installsUnderTheAccountsHomeNotHome() throws Exception {
        Path sandbox = Files.createDirectories(tmp.resolve("sandbox"));
        account = home;
        Run r = install(Map.of("HOME", sandbox.toString()));
        assertEquals(0, r.code(), r.output());
        assertEquals(data().toRealPath().resolve("current/bin/fornax"), Files.readSymbolicLink(link()));
        try (Stream<Path> files = Files.list(sandbox)) {
            assertEquals(List.of(), files.toList(), "nothing in HOME's folder");
        }
    }

    /** With no home in the user database it fails, saying so, before anything is made. */
    @Test
    void failsWhenTheUserDatabaseHasNoHome() throws Exception {
        account = NO_ACCOUNT;
        Run r = install();
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("can't find the home of the user ") && r.output().contains(
                " in the user database (getent passwd, or dscl on macOS): fornax installs under it, whatever HOME says"),
                r.output());
        assertFalse(Files.exists(home.resolve(".local")), r.output());
    }

    /**
     * A home the user database gives that can't be installed under fails, saying what is wrong with it and naming it,
     * before anything is made: none (an empty field), one that isn't a full path, one that isn't there (never made
     * here), and / (never written in, which root could). HOME is no fallback (#1261, #1305).
     */
    @Test
    void failsOnAHomeInTheUserDatabaseItCantInstallUnder() throws Exception {
        Path missing = tmp.resolve("gone/home");
        Map<Path, String> cases = new java.util.LinkedHashMap<>();
        cases.put(Path.of(""), "can't find the home of the user ");
        cases.put(Path.of("relative/home"), "the user database gives relative/home as the home of the user ");
        cases.put(missing, " in the user database, " + missing + ", isn't there: fornax installs under it");
        cases.put(Path.of("/"), "the user database gives / as the home of the user ");
        for (var c : cases.entrySet()) {
            account = c.getKey();
            Run r = install(Map.of("FORNAX_HOME", tmp.resolve("fx").toString(),
                    "FORNAX_BIN_DIR", tmp.resolve("bin").toString()));
            assertEquals(1, r.code(), c.getKey() + ": " + r.output());
            assertTrue(r.output().contains(c.getValue()), c.getKey() + ": " + r.output());
            assertTrue(r.output().contains("whatever HOME says"), c.getKey() + ": " + r.output());
            assertFalse(r.output().contains("not found") || r.output().contains("mkdir:"), r.output());
            for (Path p : List.of(home.resolve(".local"), tmp.resolve("gone"), tmp.resolve("fx"), tmp.resolve("bin")))
                assertFalse(Files.exists(p), c.getKey() + ": made " + p + ": " + r.output());
        }
    }

    /**
     * A home the user database gives that this user can't write fails, naming the record's folder in it, whatever
     * FORNAX_HOME and FORNAX_BIN_DIR say (the record is always there); one FORNAX_BIN_DIR names that can't be made fails
     * saying to set it elsewhere.
     */
    @Test
    void failsOnAHomeItCantWriteAndSaysWhatToDo() throws Exception {
        assumeTrue((Integer) Files.getAttribute(tmp, "unix:uid") != 0, "run as root");
        Path readOnly = Files.createDirectories(tmp.resolve("read-only-home"));
        chmod("555", readOnly);
        try {
            account = readOnly;
            Run r = install(Map.of("FORNAX_HOME", tmp.resolve("fx").toString(),
                    "FORNAX_BIN_DIR", tmp.resolve("bin").toString()));
            assertEquals(1, r.code(), r.output());
            assertTrue(r.output().contains("can't make " + readOnly + "/.local/share/fornax, where the install record"
                    + " goes under the home of the user "), r.output());
            assertTrue(r.output().contains("Give "), r.output());
            assertFalse(Files.exists(tmp.resolve("fx")) || Files.exists(tmp.resolve("bin")), r.output());
        } finally {
            chmod("755", readOnly);
        }

        account = null;
        Path blocked = Files.writeString(tmp.resolve("a-file"), "");
        Run r = install(Map.of("FORNAX_BIN_DIR", blocked.resolve("bin").toString()));
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("or " + blocked.resolve("bin")
                + ": set FORNAX_HOME or FORNAX_BIN_DIR to a folder you can write"), r.output());
        assertFalse(Files.exists(data().resolve("current")), r.output());
    }

    /**
     * An install an earlier install.sh made under XDG_DATA_HOME is left as it is and named, with where the new one is
     * and how to remove the old (and what its server folder is); the old link to it is replaced by the new one's.
     */
    @Test
    void namesAnEarlierInstallUnderXdgDataHome() throws Exception {
        Path xdg = tmp.resolve("xdg");
        Run old = install(Map.of("FORNAX_HOME", xdg.resolve("fornax").toString()));   // where 0.4.8 put it
        assertEquals(0, old.code(), old.output());
        Path legacy = xdg.resolve("fornax").toRealPath();
        // and its record with it, as 0.4.8 wrote it
        Files.move(data().resolve("install.json"), legacy.resolve("install.json"));
        Files.createDirectories(legacy.resolve("server"));
        assertEquals(legacy.resolve("current/bin/fornax"), Files.readSymbolicLink(link()));

        Run r = install(Map.of("XDG_DATA_HOME", xdg.toString()));
        assertEquals(0, r.code(), r.output());
        assertEquals(data().toRealPath().resolve("current/bin/fornax"), Files.readSymbolicLink(link()),
                "the old link is replaced");
        assertTrue(r.output().contains("An earlier fornax is installed in " + legacy + ", under XDG_DATA_HOME, which no "
                + "longer moves where fornax\ninstalls: this one is in " + data().toRealPath() + ", under your account's "
                + "home, and apps use it first. Remove the old one:"), r.output());
        assertTrue(r.output().contains("  rm -rf \"" + legacy + "\"/fornax-cli-* \"" + legacy + "/current\" \"" + legacy
                + "/install.json\""), r.output());
        assertTrue(r.output().contains("Its server folder, " + legacy + "/server, holds the shared server's pins"),
                r.output());
        assertTrue(Files.exists(legacy.resolve("install.json")), "the old one is left as it is");
        assertTrue(Files.isSymbolicLink(legacy.resolve("current")));

        // named each time, until it is removed; not named once it is
        Run again = install(Map.of("XDG_DATA_HOME", xdg.toString()));
        assertTrue(again.output().contains("An earlier fornax is installed in " + legacy), again.output());
        try (Stream<Path> versions = Files.list(legacy)) {
            for (Path v : versions.filter(v -> v.getFileName().toString().startsWith("fornax-cli-")).toList())
                deleteTree(v);
        }
        Files.delete(legacy.resolve("current"));
        Files.delete(legacy.resolve("install.json"));
        Run removed = install(Map.of("XDG_DATA_HOME", xdg.toString()));
        assertFalse(removed.output().contains("An earlier fornax"), removed.output());
    }

    /**
     * An earlier install under an XDG_DATA_HOME reached through a link (or given with a trailing slash) is the one its
     * link points to, by the real path the earlier install.sh wrote in it: that link is replaced, never refused.
     */
    @Test
    void anEarlierInstallThroughALinkedXdgDataHomeIsReplaced() throws Exception {
        Path real = Files.createDirectories(tmp.resolve("real-xdg")), xdg = tmp.resolve("xdg");
        Files.createSymbolicLink(xdg, real);
        assertEquals(0, install(Map.of("FORNAX_HOME", xdg.resolve("fornax").toString())).code());
        Files.move(data().resolve("install.json"), real.resolve("fornax/install.json"));
        Run r = install(Map.of("XDG_DATA_HOME", xdg + "/"));
        assertEquals(0, r.code(), r.output());
        assertEquals(data().toRealPath().resolve("current/bin/fornax"), Files.readSymbolicLink(link()));
        assertTrue(r.output().contains("An earlier fornax is installed in " + real.toRealPath().resolve("fornax")),
                r.output());
    }

    /** The message that names sets kept elsewhere, which Fornax4j doesn't use, and where to move them. */
    String setsNamed(Path... candidates) throws IOException {
        Path sets = data().toRealPath().resolve("sets");
        StringBuilder m = new StringBuilder("Fornax4j keeps fine-tune sets in " + sets + " now. These earlier"
                + " ones aren't used:");
        for (Path c : candidates) m.append("\n  ").append(c);
        return m.append("\nMove what you want to keep into ").append(sets).append(" (nothing was moved or deleted).")
                .toString();
    }

    /**
     * The shared server keeps fine-tune sets in the account's own folder whatever FORNAX_HOME says (#1261): sets an
     * install made with FORNAX_HOME=/x kept in /x/sets are moved there, by one rename, when the account has none,
     * an empty sets folder included; and never again once they are there.
     */
    @Test
    void fornaxHomesSetsAreMovedInWhenTheAccountHasNone() throws Exception {
        Path x = tmp.resolve("x");
        Map<String, String> env = Map.of("FORNAX_HOME", x.toString(), "FORNAX_BIN_DIR", tmp.resolve("bin").toString());
        assertEquals(0, install(env).code());
        Files.writeString(Files.createDirectories(x.resolve("sets/a-set")).resolve("a.json"), "{}");
        Files.createDirectories(data().resolve("sets"));   // empty, as a pull that kept nothing may leave it
        Run r = install(env);
        assertEquals(0, r.code(), r.output());
        Path sets = data().toRealPath().resolve("sets");
        assertEquals("{}", Files.readString(sets.resolve("a-set/a.json")), r.output());
        assertFalse(Files.exists(x.resolve("sets")), r.output());
        assertTrue(r.output().contains("Moved the fine-tune sets in " + x.toRealPath().resolve("sets") + " to " + sets
                + ", where Fornax4j keeps them now."), r.output());
        Run again = install(env);
        assertFalse(again.output().contains("fine-tune sets"), again.output());
    }

    /** Sets kept under XDG_DATA_HOME, where Fornax4j kept them up to 0.4.8, are moved in too. */
    @Test
    void anXdgDataHomesSetsAreMovedIn() throws Exception {
        Path xdg = tmp.resolve("xdg"), old = xdg.resolve("fornax/sets");
        Files.writeString(Files.createDirectories(old.resolve("a-set")).resolve("a.json"), "{}");
        Path oldReal = old.toRealPath();
        Run r = install(Map.of("XDG_DATA_HOME", xdg.toString()));
        assertEquals(0, r.code(), r.output());
        Path sets = data().toRealPath().resolve("sets");
        assertEquals("{}", Files.readString(sets.resolve("a-set/a.json")), r.output());
        assertFalse(Files.exists(old), r.output());
        assertTrue(r.output().contains("Moved the fine-tune sets in " + oldReal + " to " + sets), r.output());
    }

    /**
     * With sets in both FORNAX_HOME and XDG_DATA_HOME, or in one and the account's own folder, nothing is moved or
     * deleted: one message names those not used, and where to move what to keep.
     */
    @Test
    void earlierSetsWithNoOneWayToMoveThemAreNamed() throws Exception {
        Path x = tmp.resolve("x"), xdg = tmp.resolve("xdg");
        Files.createDirectories(x.resolve("sets/a-set"));
        Files.createDirectories(xdg.resolve("fornax/sets/b-set"));
        Run both = install(Map.of("FORNAX_HOME", x.toString(), "XDG_DATA_HOME", xdg.toString()));
        assertEquals(0, both.code(), both.output());
        assertTrue(both.output().contains(setsNamed(x.toRealPath().resolve("sets"),
                xdg.toRealPath().resolve("fornax/sets"))), both.output());
        assertTrue(Files.isDirectory(x.resolve("sets/a-set")) && Files.isDirectory(xdg.resolve("fornax/sets/b-set")));
        assertFalse(Files.exists(data().resolve("sets")), both.output());

        Files.createDirectories(data().resolve("sets/c-set"));
        Run mine = install(Map.of("FORNAX_HOME", x.toString()));
        assertEquals(0, mine.code(), mine.output());
        assertTrue(mine.output().contains(setsNamed(x.toRealPath().resolve("sets"))), mine.output());
        assertTrue(Files.isDirectory(x.resolve("sets/a-set")), mine.output());
        try (Stream<Path> in = Files.list(data().resolve("sets"))) {
            assertEquals(List.of(data().resolve("sets/c-set")), in.toList(), mine.output());
        }
    }

    /** With no FORNAX_HOME and no XDG_DATA_HOME install, nothing is said of sets, whether the account has any or not. */
    @Test
    void saysNothingOfSetsWithNoEarlierPlace() throws Exception {
        Run r = install();
        assertEquals(0, r.code(), r.output());
        assertFalse(r.output().contains("fine-tune sets"), r.output());
        Files.createDirectories(data().resolve("sets/a-set"));
        Run again = install();
        assertFalse(again.output().contains("fine-tune sets"), again.output());
        assertTrue(Files.isDirectory(data().resolve("sets/a-set")));
    }

    /**
     * Run again with another FORNAX_HOME, or none, the account's record names the new install: the install the record
     * named before is named, with how to remove its versions, both ways. Its sets don't move with the versions, as
     * Fornax4j keeps them in the account's folder: those in a FORNAX_HOME given are named when the account has
     * its own.
     */
    @Test
    void switchingFornaxHomeNamesTheInstallTheRecordNamedBefore() throws Exception {
        Path x = tmp.resolve("x");
        assertEquals(0, install(Map.of("FORNAX_HOME", x.toString(), "FORNAX_BIN_DIR", tmp.resolve("b1").toString()))
                .code());
        Files.createDirectories(x.resolve("sets/a-set"));
        Run r = install(Map.of("FORNAX_BIN_DIR", tmp.resolve("b2").toString()));
        assertEquals(0, r.code(), r.output());
        Path real = x.toRealPath();
        assertTrue(r.output().contains("The install record named an earlier fornax in " + real + ": it names this one"
                + " now. Remove the old one:\n\n  rm -rf \"" + real + "\"/fornax-cli-* \"" + real + "/current\""),
                r.output());
        assertFalse(r.output().contains("fine-tune sets"), r.output());
        assertTrue(Files.isDirectory(x.resolve("sets/a-set")), r.output());
        // and back: the account's own folder is named, never with its record
        Files.createDirectories(data().resolve("sets/b-set"));
        Run back = install(Map.of("FORNAX_HOME", x.toString(), "FORNAX_BIN_DIR", tmp.resolve("b3").toString()));
        assertEquals(0, back.code(), back.output());
        Path d = data().toRealPath();
        assertTrue(back.output().contains("  rm -rf \"" + d + "\"/fornax-cli-* \"" + d + "/current\"\n"), back.output());
        assertTrue(back.output().contains(setsNamed(real.resolve("sets"))), back.output());
        assertTrue(Files.isDirectory(d.resolve("sets/b-set")) && Files.isDirectory(real.resolve("sets/a-set")));
        assertTrue(Files.exists(d.resolve("install.json")));
        // named once: the record names this install now
        Run again = install(Map.of("FORNAX_HOME", x.toString(), "FORNAX_BIN_DIR", tmp.resolve("b3").toString()));
        assertFalse(again.output().contains("The install record named an earlier fornax"), again.output());
    }

    /** A link of the earlier install's that isn't to the XDG_DATA_HOME install is still refused. */
    @Test
    void anotherLinkIsStillRefusedWithAnEarlierInstall() throws Exception {
        Path xdg = tmp.resolve("xdg");
        assertEquals(0, install(Map.of("FORNAX_HOME", xdg.resolve("fornax").toString())).code());
        Files.delete(link());
        Files.createSymbolicLink(link(), tmp.resolve("elsewhere/fornax"));
        Run r = install(Map.of("XDG_DATA_HOME", xdg.toString()));
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("is already there and isn't this script's link"), r.output());
    }

    static void deleteTree(Path p) throws IOException {
        try (Stream<Path> all = Files.walk(p)) {
            for (Path f : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(f);
        }
    }

    @Test
    void saysWhenAnotherFornaxComesFirstOnPath() throws Exception {
        Path other = script(tmp.resolve("other/fornax"), "echo studio\n");
        Run r = install(Map.of("PATH", other.getParent() + ":" + link().getParent() + ":" + System.getenv("PATH")));
        assertEquals(0, r.code(), r.output());
        assertTrue(r.output().contains("Another fornax comes first on PATH: " + other), r.output());
        assertFalse(r.output().contains("export PATH"), r.output());
        assertTrue(Files.isSymbolicLink(link()));
    }

    @Test
    void picksTheNativesByUname() throws Exception {
        // uname (and sysctl, which says whether a Mac's shell runs under Rosetta) stood in for, first on PATH
        Path fake = tmp.resolve("fake");
        script(fake.resolve("uname"), "case \"$1\" in -s) echo \"$FAKE_OS\" ;; -m) echo \"$FAKE_ARCH\" ;; esac\n");
        script(fake.resolve("sysctl"), "echo \"$FAKE_ROSETTA\"\n");
        String path = fake + ":" + System.getenv("PATH");

        Run arm = install(Map.of("PATH", path, "FAKE_OS", "Linux", "FAKE_ARCH", "aarch64"));
        assertEquals(1, arm.code(), arm.output());
        assertTrue(arm.output().contains("no natives for Linux aarch64"), arm.output());
        Run intel = install(Map.of("PATH", path, "FAKE_OS", "Darwin", "FAKE_ARCH", "x86_64", "FAKE_ROSETTA", "0"));
        assertEquals(1, intel.code(), intel.output());
        assertTrue(intel.output().contains("no natives for Intel Macs: on a Mac it needs Apple silicon"), intel.output());
        assertFalse(intel.output().contains("#building") || intel.output().contains("Intel Macs yet"), intel.output());
        assertFalse(Files.exists(link()) || Files.isSymbolicLink(link()));

        Run rosetta = install(Map.of("PATH", path, "FAKE_OS", "Darwin", "FAKE_ARCH", "x86_64", "FAKE_ROSETTA", "1"));
        assertEquals(0, rosetta.code(), rosetta.output());
        assertTrue(rosetta.output().contains("for macos-aarch64-metal"), rosetta.output());
    }

    /** The same environment, with one more variable set. */
    static Map<String, String> withEnv(Map<String, String> env, String key, String value) {
        var out = new java.util.HashMap<>(env);
        out.put(key, value);
        return out;
    }

    @Test
    void suggestsTheMacsOtherJavaOnlyWhenItsNewEnough() throws Exception {
        // A Mac (uname and sysctl stood in for), whose JAVA_HOME is a Java 17 folder that is too old
        Path fake = tmp.resolve("fake");
        script(fake.resolve("uname"), "case \"$1\" in -s) echo \"$FAKE_OS\" ;; -m) echo \"$FAKE_ARCH\" ;; esac\n");
        script(fake.resolve("sysctl"), "echo \"$FAKE_ROSETTA\"\n");
        String path = fake + ":" + System.getenv("PATH");
        Path jdk17 = tmp.resolve("jdk17");
        script(jdk17.resolve("bin/java"), "echo 'openjdk version \"17.0.2\" 2022-01-18' >&2\n");
        Map<String, String> mac = Map.of("PATH", path, "FAKE_OS", "Darwin", "FAKE_ARCH", "arm64",
                "JAVA_HOME", jdk17.toString());

        // One java_home stand-in for both runs: it answers with whatever folder FAKE_JDK names
        Path javaHome = script(tmp.resolve("java_home/java_home"), "echo \"$FAKE_JDK\"\n");
        Map<String, String> onMac = withEnv(mac, "FORNAX_TEST_JAVA_HOME", javaHome.toString());

        // java_home answers with a folder whose java is 23, so the script suggests it
        Path jdk23 = tmp.resolve("jdk23");
        script(jdk23.resolve("bin/java"), "echo 'openjdk version \"23\" 2024-09-17' >&2\n");
        Run good = install(withEnv(onMac, "FAKE_JDK", jdk23.toString()));
        assertEquals(0, good.code(), good.output());
        assertTrue(good.output().contains("the one it would run on is Java 17 (" + jdk17.resolve("bin/java") + ", from JAVA_HOME)"), good.output());
        assertTrue(good.output().contains("This Mac has one at " + jdk23 + ": export JAVA_HOME=\"" + jdk23 + "\""), good.output());
        assertFalse(good.output().contains("sdk install java"), good.output());

        // java_home answers with a folder whose java is 21, which fornax can't run on, so the script lists the installs instead
        Path jdk21 = tmp.resolve("jdk21");
        script(jdk21.resolve("bin/java"), "echo 'openjdk version \"21.0.12\" 2024-07-16' >&2\n");
        Run old = install(withEnv(onMac, "FAKE_JDK", jdk21.toString()));
        assertEquals(0, old.code(), old.output());
        assertFalse(old.output().contains("This Mac has one"), old.output());
        assertTrue(old.output().contains("sdk install java"), old.output());
        assertTrue(old.output().contains("brew install openjdk"), old.output());
    }

    @Test
    void saysHowToGetJavaWhenItsTooOld() throws Exception {
        Path java = script(tmp.resolve("java"), "echo 'openjdk version \"17.0.2\" 2022-01-18' >&2\n");
        Run r = install(Map.of("FORNAX_JAVA", java.toString()));
        assertEquals(0, r.code(), r.output());  // fornax is installed all the same
        assertTrue(r.output().contains("is Java 17"), r.output());
        assertTrue(r.output().contains("sdk install java"), r.output());

        // Java 8 says "1.8.0_..."
        Path java8 = script(tmp.resolve("java8"), "echo 'openjdk version \"1.8.0_292\"' >&2\n");
        Run eight = install(Map.of("FORNAX_JAVA", java8.toString()));
        assertEquals(0, eight.code(), eight.output());
        assertTrue(eight.output().contains("is Java 8 ("), eight.output());

        Run none = install(Map.of("FORNAX_JAVA", tmp.resolve("nowhere/java").toString()));
        assertEquals(0, none.code(), none.output());
        assertTrue(none.output().contains("doesn't run"), none.output());
    }

    @Test
    void refusesAZipSha256SumsListsButTheReleaseHasnt() throws Exception {
        Files.delete(dist.resolve("fornax-cli-" + VERSION + "-linux-x86_64-vulkan.zip"));
        Files.delete(dist.resolve("fornax-cli-" + VERSION + "-macos-aarch64-metal.zip"));
        Run r = install();
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("couldn't download file://" + dist + "/fornax-cli-" + VERSION + "-"), r.output());
        assertEquals(List.of(), leftIn(data()));
    }

    @Test
    void refusesANameOrChecksumInSha256SumsThatIsntOne() throws Exception {
        // The version in the zip's name becomes a folder name, so a name like this one must go no further
        String sums = Files.readString(dist.resolve("SHA256SUMS"))
                .replace("fornax-cli-" + VERSION + "-", "fornax-cli-../x-");
        Files.writeString(dist.resolve("SHA256SUMS"), sums);
        Run name = install();
        assertEquals(1, name.code(), name.output());
        assertTrue(name.output().contains("not a version: ../x"), name.output());

        publish(ZIP);
        sums = Files.readString(dist.resolve("SHA256SUMS")).replaceAll("(?m)^[0-9a-f]{64}", "abc");
        Files.writeString(dist.resolve("SHA256SUMS"), sums);
        Run sum = install();
        assertEquals(1, sum.code(), sum.output());
        assertTrue(sum.output().contains("not a SHA-256 for fornax-cli-" + VERSION), sum.output());
        assertEquals(List.of(), leftIn(data()));
    }

    @Test
    void downloadsFromTheReleaseAskedForOrTheLatest() throws Exception {
        // curl stood in for: it says what it was asked for, and fails as it does on a 404
        Path log = tmp.resolve("curl.log");
        Path fake = script(tmp.resolve("fake/curl"), "printf '%s\\n' \"$@\" >> \"$FAKE_LOG\"; exit 22\n").getParent();
        Map<String, String> env = new HashMap<>(Map.of("FORNAX_DIST_URL", "", "FAKE_LOG", log.toString()));
        env.put("PATH", fake + ":" + System.getenv("PATH"));

        Run latest = install(env);
        assertEquals(1, latest.code(), latest.output());
        String repo = "https://github.com/liberation-data/fornax4j/releases/";
        assertTrue(Files.readAllLines(log).contains(repo + "latest/download/SHA256SUMS"), Files.readString(log));
        assertTrue(latest.output().contains("Releases before 0.3.0"), latest.output());

        Files.delete(log);
        env.put("FORNAX_VERSION", "v0.3.0");
        Run asked = install(env);
        assertEquals(1, asked.code(), asked.output());
        List<String> args = Files.readAllLines(log);
        assertTrue(args.contains(repo + "download/v0.3.0/SHA256SUMS"), args.toString());
        assertTrue(args.contains("=https"), "curl may leave https: " + args);

        Files.delete(log);
        env.put("FORNAX_VERSION", "latest");
        Run named = install(env);
        assertEquals(1, named.code(), named.output());
        assertTrue(Files.readAllLines(log).contains(repo + "latest/download/SHA256SUMS"), Files.readString(log));
    }

    /** A folder of links to every command on this PATH but those named, to be the whole PATH of a run. */
    Path pathWithout(String folder, String... missing) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve(folder));
        for (String dir : System.getenv("PATH").split(":")) {
            if (!Files.isDirectory(Path.of(dir))) continue;
            try (Stream<Path> commands = Files.list(Path.of(dir))) {
                for (Path c : (Iterable<Path>) commands::iterator) {
                    String name = c.getFileName().toString();
                    Path link = bin.resolve(name);
                    boolean taken = Files.exists(link, LinkOption.NOFOLLOW_LINKS);
                    if (!List.of(missing).contains(name) && !taken) {
                        Files.createSymbolicLink(link, c);
                    }
                }
            }
        }
        return bin;
    }

    @Test
    void refusesAWgetThatCantKeepToHttps() throws Exception {
        // A PATH with every command this one has but curl, and BusyBox's wget, whose options have no --https-only
        Path bin = pathWithout("no-curl", "curl", "wget");
        script(bin.resolve("wget"),
                "echo 'BusyBox v1.36.1 multi-call binary.'; echo 'Usage: wget [-cqS] [--spider] [-O FILE] URL...'; exit 1\n");
        Run r = install(Map.of("PATH", bin.toString(), "FORNAX_DIST_URL", "https://fornax4j.invalid"));
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("needs curl, or a wget with --https-only"), r.output());
        assertFalse(r.output().contains("no SHA256SUMS"), r.output());
        assertEquals(List.of(), leftIn(data()));

        // GNU wget has --https-only, and is asked for it; this one says what it was asked for and fails as on a 404
        Path log = tmp.resolve("wget.log");
        script(bin.resolve("wget"), "case \"$1\" in --help) echo '       --https-only'; exit 0 ;; esac\n"
                + "printf '%s\\n' \"$@\" >> \"$FAKE_LOG\"; exit 8\n");
        Run gnu = install(Map.of("PATH", bin.toString(), "FORNAX_DIST_URL", "https://fornax4j.invalid", "FAKE_LOG", log.toString()));
        assertEquals(1, gnu.code(), gnu.output());
        assertTrue(gnu.output().contains("no SHA256SUMS at https://fornax4j.invalid"), gnu.output());
        List<String> args = Files.readAllLines(log);
        assertTrue(args.contains("--https-only") && args.contains("https://fornax4j.invalid/SHA256SUMS"), args.toString());
        assertEquals(List.of(), leftIn(data()));
    }

    @Test
    void refusesAUrlThatIsntHttpsOrFile() throws Exception {
        Run r = install(Map.of("FORNAX_DIST_URL", "http://fornax4j.invalid"));
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("not an https:// or file:// URL: http://fornax4j.invalid/SHA256SUMS"), r.output());
        assertEquals(List.of(), leftIn(data()));
    }

    @Test
    void saysHowToGetJavaWhenThereIsNone() throws Exception {
        Path bin = pathWithout("no-java", "java");
        Run none = install(Map.of("PATH", bin.toString(), "JAVA_HOME", ""));
        assertEquals(0, none.code(), none.output());
        assertTrue(none.output().contains("found none (no FORNAX_JAVA or JAVA_HOME"), none.output());

        // With no FORNAX_JAVA or JAVA_HOME, the java on PATH
        Path java = script(bin.resolve("java"), "echo 'openjdk version \"25\" 2025-09-16' >&2\n");
        Run path = install(Map.of("PATH", bin.toString(), "JAVA_HOME", ""));
        assertEquals(0, path.code(), path.output());
        assertTrue(path.output().contains("Java:    25, at " + java + " (from PATH)"), path.output());
    }

    /**
     * It writes the Java it found into the installed launcher, by its full path, quoted for the shell, so the launcher
     * runs it whatever JAVA_HOME the one who runs it has: an app that starts the shared server through it gives it no
     * JAVA_HOME at all (#1261). FORNAX_JAVA still picks another.
     */
    @Test
    void theInstalledLauncherRunsTheJavaItFound() throws Exception {
        Path found = script(tmp.resolve("o'jdk $x/bin/java"),
                "case \"$1\" in -version) echo 'openjdk version \"25\" 2025-09-16' >&2 ;; *) echo 'ran the found java' ;; esac\n");
        Path other = script(tmp.resolve("app-jdk/bin/java"), "echo 'ran the app java'\n");
        Run r = install(Map.of("JAVA_HOME", found.getParent().getParent().toString()));
        assertEquals(0, r.code(), r.output());
        assertTrue(r.output().contains("written into the launcher"), r.output());

        Path launcher = data().toRealPath().resolve("fornax-cli-" + VERSION + "/bin/fornax");
        assertTrue(Files.readString(launcher).contains("FORNAX_DEFAULT_JAVA='" + found.toString().replace("'", "'\\''") + "'"),
                Files.readString(launcher));
        assertTrue(Files.isExecutable(launcher));
        for (Map<String, String> env : List.of(Map.of("JAVA_HOME", other.getParent().getParent().toString()), Map.<String, String>of())) {
            var pb = new ProcessBuilder(launcher.toString(), "--version").redirectErrorStream(true);
            pb.environment().remove("FORNAX_JAVA");
            pb.environment().remove("JAVA_HOME");
            pb.environment().putAll(env);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes());
            assertEquals(0, p.waitFor(), out);
            assertEquals("ran the found java\n", out, "with " + env);
        }
        var pb = new ProcessBuilder(launcher.toString(), "--version").redirectErrorStream(true);
        pb.environment().put("FORNAX_JAVA", other.toString());
        Process p = pb.start();
        assertEquals("ran the app java\n", new String(p.getInputStream().readAllBytes()), "FORNAX_JAVA still wins");
        p.waitFor();
    }

    /**
     * On a Mac whose java is /usr/bin/java, the stub SIP protects, which runs another Java with the DYLD_* variables
     * taken out (the shared server's library-path, #1261), the Java it runs is written in: java_home's.
     */
    @Test
    void onAMacTheJavaStubsJavaIsWrittenIn() throws Exception {
        Path fake = tmp.resolve("fake");
        script(fake.resolve("uname"), "case \"$1\" in -s) echo Darwin ;; -m) echo arm64 ;; esac\n");
        script(fake.resolve("sysctl"), "echo 0\n");
        Path bin = pathWithout("no-java", "java", "uname", "sysctl");
        Path stub = script(bin.resolve("java"), "echo 'openjdk version \"25\" 2025-09-16' >&2\n");
        Path jdk = tmp.resolve("jdk25");
        script(jdk.resolve("bin/java"), "echo 'openjdk version \"25\" 2025-09-16' >&2\n");
        Path javaHome = script(tmp.resolve("java_home/java_home"), "echo '" + jdk + "'\n");
        Run r = install(Map.of("PATH", fake + ":" + bin, "JAVA_HOME", "", "FORNAX_TEST_JAVA_HOME", javaHome.toString(),
                "FORNAX_TEST_JAVA_STUB", stub.toString()));
        assertEquals(0, r.code(), r.output());
        String launcher = Files.readString(data().toRealPath().resolve("fornax-cli-" + VERSION + "/bin/fornax"));
        assertTrue(launcher.contains("FORNAX_DEFAULT_JAVA='" + jdk.resolve("bin/java") + "'"), launcher);
        assertTrue(r.output().contains("written into the launcher: " + jdk.resolve("bin/java")), r.output());
    }

    /**
     * java_home, finding no Java that -v asks for, may still name one and exit 0 (its default, an older one): that
     * Java isn't written in unless it runs as 22 or newer, so the stub, which was checked, stays.
     */
    @Test
    void onAMacJavaHomesOlderJavaIsntWrittenIn() throws Exception {
        Path fake = tmp.resolve("fake");
        script(fake.resolve("uname"), "case \"$1\" in -s) echo Darwin ;; -m) echo arm64 ;; esac\n");
        script(fake.resolve("sysctl"), "echo 0\n");
        Path bin = pathWithout("no-java", "java", "uname", "sysctl");
        Path stub = script(bin.resolve("java"), "echo 'openjdk version \"25\" 2025-09-16' >&2\n");
        Path jdk = tmp.resolve("jdk21");
        script(jdk.resolve("bin/java"), "echo 'openjdk version \"21.0.2\" 2024-01-16' >&2\n");
        Path javaHome = script(tmp.resolve("java_home/java_home"),
                "echo 'Unable to find any JVMs matching version \"22+\".' >&2\necho '" + jdk + "'\n");
        Run r = install(Map.of("PATH", fake + ":" + bin, "JAVA_HOME", "", "FORNAX_TEST_JAVA_HOME", javaHome.toString(),
                "FORNAX_TEST_JAVA_STUB", stub.toString()));
        assertEquals(0, r.code(), r.output());
        String launcher = Files.readString(data().toRealPath().resolve("fornax-cli-" + VERSION + "/bin/fornax"));
        assertFalse(launcher.contains(jdk.toString()), launcher);
        assertTrue(launcher.contains("FORNAX_DEFAULT_JAVA='" + stub + "'"), launcher);
    }

    /** A Java too old to run fornax isn't written in: the launcher finds one as before. */
    @Test
    void anOldJavaIsntWrittenIntoTheLauncher() throws Exception {
        Path java = script(tmp.resolve("java"), "echo 'openjdk version \"17.0.2\" 2022-01-18' >&2\n");
        Run r = install(Map.of("FORNAX_JAVA", java.toString()));
        assertEquals(0, r.code(), r.output());
        assertTrue(Files.readString(data().toRealPath().resolve("fornax-cli-" + VERSION + "/bin/fornax"))
                .contains("FORNAX_DEFAULT_JAVA='@FORNAX_JAVA@'"));
    }

    @Test
    void saysWhenTheresNoVulkanLoader() throws Exception {
        // On Linux (uname stood in for, so a Mac runs it too), with an ldconfig that lists no libvulkan.so.1, then one
        Path fake = tmp.resolve("fake");
        script(fake.resolve("ldconfig"), "echo '\tlibc.so.6 (libc6,x86-64) => /lib64/libc.so.6'\n");
        String path = fake + ":" + System.getenv("PATH");
        Run none = installOnLinux(Map.of("PATH", path));
        assertEquals(0, none.code(), none.output());
        assertTrue(none.output().contains("No Vulkan loader (libvulkan.so.1) found"), none.output());

        script(fake.resolve("ldconfig"), "echo '\tlibvulkan.so.1 (libc6,x86-64) => /lib64/libvulkan.so.1'\n");
        Run there = installOnLinux(Map.of("PATH", path));
        assertEquals(0, there.code(), there.output());
        assertFalse(there.output().contains("No Vulkan loader"), there.output());
    }

    /**
     * A folder at dir, made with mode (setgid and sticky included), as chmod sets it; the folders above it it makes are
     * 755 under any umask, so a umask of 002 doesn't leave the one that holds fornax one others may change.
     */
    static Path folder(Path dir, String mode) throws Exception {
        Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x")));
        chmod(mode, dir);
        return dir;
    }

    static void chmod(String mode, Path file) throws Exception {
        Process p = new ProcessBuilder("chmod", mode, file.toString()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
    }

    /** A folder's mode bits, setgid and sticky included, as an octal string ("1755"); a link's own. */
    static String mode(Path file) throws Exception {
        int mode = (Integer) Files.getAttribute(file, "unix:mode", LinkOption.NOFOLLOW_LINKS);
        return Integer.toOctalString(mode & 07777);
    }

    /** The default discovery folders an older version made under a umask of 002, with a file in server. */
    Path oldDataDir(Path fornax) throws Exception {
        folder(fornax, "1775");   // sticky, which the fix keeps
        folder(fornax.resolve("server"), "775");
        Files.writeString(fornax.resolve("server/pins.json"), "{}");
        chmod("664", fornax.resolve("server/pins.json"));
        return fornax;
    }

    @Test
    void fixesTheDefaultDiscoveryFoldersAnOlderVersionMade() throws Exception {
        oldDataDir(data());
        Run r = installOnLinux();
        assertEquals(0, r.code(), r.output());
        assertEquals("1755", mode(data()));
        assertEquals("755", mode(data().resolve("server")));
        assertEquals("664", mode(data().resolve("server/pins.json")));
        assertTrue(r.output().contains("Fixed:   chmod go-w \"" + data() + "\""), r.output());
        assertTrue(r.output().contains("Fixed:   chmod go-w \"" + data().resolve("server") + "\""), r.output());
    }

    @Test
    void touchesNothingInsideServer() throws Exception {
        // The server makes hosts and each machine's folder 0700 itself; plugins and videos are its own
        oldDataDir(data());
        List<String> inside = List.of("hosts", "hosts/box", "videos", "plugins");
        for (String f : inside) folder(data().resolve("server/" + f), "775");
        Run r = installOnLinux();
        assertEquals(0, r.code(), r.output());
        assertEquals("755", mode(data().resolve("server")));
        for (String f : inside) {
            assertEquals("775", mode(data().resolve("server/" + f)), f);
            assertFalse(r.output().contains(data().resolve("server/" + f).toString()), r.output());
        }
    }

    @Test
    void leavesASetgidServerFolder() throws Exception {
        oldDataDir(data());
        chmod("2775", data().resolve("server"));
        Run r = installOnLinux();
        assertEquals(0, r.code(), r.output());
        assertEquals("1755", mode(data()));
        assertEquals("2775", mode(data().resolve("server")));
        assertTrue(r.output().contains("left " + data().resolve("server") + " as it is, as it is setgid"), r.output());
        assertTrue(r.output().contains("chmod go-w \"" + data().resolve("server") + "\""), r.output());
    }

    /**
     * A stand-in for id, on a PATH for install(): the user's own id for its first {@code calls} calls (the check of the
     * folder that holds fornax is the first), then another user's. A folder of another user's can't be made without
     * root, so the user becomes someone else instead.
     */
    Map<String, String> someoneElseAfter(int calls) throws Exception {
        // as root, the folders are root's, which the script trusts whoever the user is
        assumeTrue((Integer) Files.getAttribute(tmp, "unix:uid") != 0, "run as root");
        Path count = tmp.resolve("fake/id-calls");
        // id -un, for the account's home (account_home), is the real one's and isn't counted
        Path realId = Stream.of(System.getenv("PATH").split(":")).map(d -> Path.of(d, "id")).filter(Files::isExecutable)
                .findFirst().orElseThrow();
        Path fake = script(tmp.resolve("fake/id"), "if [ \"$1\" = -un ]; then exec '" + realId + "' -un; fi\n"
                + "n=$(cat '" + count + "' 2> /dev/null || echo 0)\n"
                + "echo $((n + 1)) > '" + count + "'\n"
                + "if [ \"$n\" -lt " + calls + " ]; then echo " + Files.getAttribute(tmp, "unix:uid")
                + "; else echo 4242424; fi\n")
                .getParent();
        return Map.of("PATH", fake + ":" + System.getenv("PATH"));
    }

    @Test
    void saysWhatItCantFixInAFolderThatIsntTheUsers() throws Exception {
        oldDataDir(data());
        Run r = installOnLinux(someoneElseAfter(1));
        assertEquals(0, r.code(), r.output());
        assertEquals("1775", mode(data()));
        assertEquals("775", mode(data().resolve("server")));
        assertTrue(r.output().contains("left " + data() + " as it is, as it isn't yours"), r.output());
        assertTrue(r.output().contains("chmod go-w \"" + data() + "\""), r.output());
        assertFalse(r.output().contains("Fixed:"), r.output());
        assertFalse(r.output().contains(data().resolve("server").toString()), "it went on into " + data());
    }

    @Test
    void fixesFornaxAndSaysWhatItCantFixInAServerThatIsntTheUsers() throws Exception {
        // id's calls: the folder that holds fornax, fornax, then server
        oldDataDir(data());
        Run r = installOnLinux(someoneElseAfter(2));
        assertEquals(0, r.code(), r.output());
        assertEquals("1755", mode(data()));
        assertEquals("775", mode(data().resolve("server")));
        assertTrue(r.output().contains("Fixed:   chmod go-w \"" + data() + "\""), r.output());
        assertTrue(r.output().contains("left " + data().resolve("server") + " as it is, as it isn't yours"),
                r.output());
    }

    @Test
    void fixesFornaxWithoutAServerFolder() throws Exception {
        folder(data(), "775");
        Run r = installOnLinux();
        assertEquals(0, r.code(), r.output());
        assertEquals("755", mode(data()));
        assertFalse(Files.exists(data().resolve("server")));
        assertFalse(r.output().contains("left "), r.output());
    }

    @Test
    void goesIntoNoFolderOfSomeoneElses() throws Exception {
        // fornax needs no change, but whoever it belongs to could put a link in server's place before the chmod
        oldDataDir(data());
        chmod("755", data());
        Run r = installOnLinux(someoneElseAfter(1));
        assertEquals(0, r.code(), r.output());
        assertEquals("775", mode(data().resolve("server")));
        assertFalse(r.output().contains("Fixed:") || r.output().contains("left "), r.output());
    }

    @Test
    void touchesNothingInAFolderOthersCouldChange() throws Exception {
        // Whoever else may write the folder that holds fornax could put a link in its place before the chmod
        Path xdg = oldDataDir(data()).getParent();   // ~/.local/share, the folder that holds it
        chmod("775", xdg);
        Run r = installOnLinux(Map.of());
        assertEquals(0, r.code(), r.output());
        assertEquals("1775", mode(xdg.resolve("fornax")));
        assertEquals("775", mode(xdg.resolve("fornax/server")));
        assertFalse(r.output().contains("Fixed:"), r.output());
        String left = "left " + xdg.resolve("fornax") + " as it is, as others may change " + xdg + ", which holds it";
        assertTrue(r.output().contains(left), r.output());
        assertEquals(1, r.output().lines().filter(l -> l.contains("left ")).count(), r.output());

        // sticky, as /tmp is: others can't move what is the user's in it
        chmod("1777", xdg);
        Run sticky = installOnLinux(Map.of());
        assertEquals(0, sticky.code(), sticky.output());
        assertEquals("755", mode(xdg.resolve("fornax/server")));
    }

    @Test
    void touchesNothingInAFolderOfSomeoneElses() throws Exception {
        // The folder that holds fornax isn't root's or the user's: whoever it belongs to could put a link in its place
        oldDataDir(data());
        Run r = installOnLinux(someoneElseAfter(0));
        assertEquals(0, r.code(), r.output());
        assertEquals("1775", mode(data()));
        assertEquals("775", mode(data().resolve("server")));
        assertFalse(r.output().contains("Fixed:"), r.output());
        assertTrue(r.output().contains("left " + data() + " as it is, as others may change"), r.output());
    }

    @Test
    void goesNoFurtherThanAFolderItCouldntFix() throws Exception {
        oldDataDir(data());
        String chmod = Stream.of(System.getenv("PATH").split(":")).map(d -> Path.of(d, "chmod"))
                .filter(Files::isExecutable).findFirst().orElseThrow().toString();
        Path fake = script(tmp.resolve("fake/chmod"), "[ \"$1\" != go-w ] || exit 1\nexec '" + chmod + "' \"$@\"\n")
                .getParent();
        Run r = installOnLinux(Map.of("PATH", fake + ":" + System.getenv("PATH")));
        assertEquals(0, r.code(), r.output());
        assertEquals("1775", mode(data()));
        assertEquals("775", mode(data().resolve("server")));
        assertTrue(r.output().contains("couldn't fix " + data() + ", which fornax server refuses"), r.output());
        assertTrue(r.output().contains("chmod go-w \"" + data() + "\""), r.output());
        assertFalse(r.output().contains("Fixed:") || r.output().contains(data().resolve("server").toString()),
                r.output());
    }

    @Test
    void fixesTheFoldersInZsh() throws Exception {
        withZsh();
        oldDataDir(data());
        Run r = installOnLinux();
        assertEquals(0, r.code(), r.output());
        assertEquals("1755", mode(data()));
        assertEquals("755", mode(data().resolve("server")));
    }

    @Test
    void followsNoLinkAtTheDiscoveryFolders() throws Exception {
        // server a link: what it leads to isn't touched
        Path elsewhere = oldDataDir(tmp.resolve("elsewhere/fornax"));
        folder(data(), "755");
        Files.createSymbolicLink(data().resolve("server"), elsewhere.resolve("server"));
        Run r = installOnLinux();
        assertEquals(0, r.code(), r.output());
        assertEquals("775", mode(elsewhere.resolve("server")));
        assertFalse(r.output().contains("Fixed:") || r.output().contains("left "), r.output());

        // fornax itself a link: nothing it leads to is touched
        Path moved = oldDataDir(tmp.resolve("moved/fornax"));
        try (Stream<Path> all = Files.walk(data())) {
            all.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
        Files.delete(link());
        Files.createSymbolicLink(data(), moved);
        Run top = installOnLinux();
        assertEquals(0, top.code(), top.output());
        assertEquals("1775", mode(moved));
        assertEquals("775", mode(moved.resolve("server")));
        assertFalse(top.output().contains("Fixed:") || top.output().contains("left "), top.output());
    }

    @Test
    void leavesTheDataDirItIsToldOfAloneAndFixesTheDefault() throws Exception {
        Path told = oldDataDir(tmp.resolve("told/fornax"));
        oldDataDir(data());
        Run r = installOnLinux(Map.of("FORNAX_DATA_DIR", told.resolve("server").toString()));
        assertEquals(0, r.code(), r.output());
        assertEquals("1775", mode(told));
        assertEquals("775", mode(told.resolve("server")));
        assertFalse(r.output().contains(told.toString()), r.output());
        assertEquals("755", mode(data().resolve("server")));
    }

    @Test
    void fixesTheFoldersUnderTheHomeWhateverXdgDataHomeSays() throws Exception {
        // the shared server's data directory is under the home since #1261: XDG_DATA_HOME no longer moves it
        Path xdg = oldDataDir(tmp.resolve("xdg/fornax"));
        oldDataDir(data());
        Run r = installOnLinux(Map.of("XDG_DATA_HOME", xdg.getParent().toString()));
        assertEquals(0, r.code(), r.output());
        assertEquals("775", mode(xdg.resolve("server")), "no server's default any more: left alone");
        assertEquals("755", mode(data().resolve("server")));
    }

    @Test
    void fixesTheMacsDefaultDiscoveryFolders() throws Exception {
        Path fake = tmp.resolve("fake");
        script(fake.resolve("uname"), "case \"$1\" in -s) echo Darwin ;; -m) echo arm64 ;; esac\n");
        Path mac = oldDataDir(home.resolve("Library/Application Support/fornax"));
        oldDataDir(data());
        Run r = install(Map.of("PATH", fake + ":" + System.getenv("PATH")));
        assertEquals(0, r.code(), r.output());
        assertEquals("1755", mode(mac));
        assertEquals("755", mode(mac.resolve("server")));
        assertTrue(r.output().contains("Fixed:   chmod go-w \"" + mac.resolve("server") + "\""), r.output());
        assertEquals("775", mode(data().resolve("server")));
    }

    @Test
    void leavesFoldersThatAreRightAsTheyAreAndSaysNothing() throws Exception {
        folder(data(), "1700");
        folder(data().resolve("server"), "2755");   // setgid, but needs nothing, so nothing is said of it
        Run first = installOnLinux();
        assertEquals(0, first.code(), first.output());
        // fornax's own ctime changes as versions go in and out of it
        Object ctime = Files.getAttribute(data().resolve("server"), "unix:ctime");
        Thread.sleep(20);
        Run again = installOnLinux();
        assertEquals(0, again.code(), again.output());
        for (Run r : List.of(first, again)) {
            assertFalse(r.output().contains("Fixed:") || r.output().contains("left "), r.output());
        }
        assertEquals("1700", mode(data()));
        assertEquals("2755", mode(data().resolve("server")));
        assertEquals(ctime, Files.getAttribute(data().resolve("server"), "unix:ctime"));
        assertFalse(Files.exists(home.resolve("Library")));
    }

    @Test
    void makesNoDiscoveryFolder() throws Exception {
        Run r = installOnLinux();
        assertEquals(0, r.code(), r.output());
        assertFalse(Files.exists(data().resolve("server")));
        assertFalse(r.output().contains("Fixed:"), r.output());
    }

    static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    /**
     * What a Linux machine with these GPUs' vendor ids (several have a space between them), Vulkan driver files (a name
     * in /usr/share/vulkan/icd.d, or a path) and libraries would be told.
     */
    String gpuAdvice(String vendor, List<String> icds, String libraries) throws Exception {
        return gpuAdvice(vendor, icds, libraries, Map.of());
    }

    String gpuAdvice(String vendor, List<String> icds, String libraries, Map<String, String> env) throws Exception {
        Path root = Files.createTempDirectory(tmp, "root");
        if (vendor != null) {
            int card = 1;
            for (String v : vendor.split(" ")) {
                Files.writeString(Files.createDirectories(root.resolve("sys/class/drm/card" + card++ + "/device")).resolve("vendor"), v + "\n");
            }
            Files.createDirectories(root.resolve("sys/class/drm/card1-DP-1"));   // a connector, which is no card
        }
        Path dir = Files.createDirectories(root.resolve("usr/share/vulkan/icd.d"));
        for (String icd : icds) {
            Path file = icd.startsWith("/") ? root.resolve(icd.substring(1)) : dir.resolve(icd);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "{}");
        }
        Path fake = Files.createTempDirectory(tmp, "bin");
        script(fake.resolve("ldconfig"), "echo '" + libraries + "'\n");
        Map<String, String> e = new HashMap<>(Map.of("PATH", fake + ":" + System.getenv("PATH"), "FORNAX_TEST_ROOT", root.toString()));
        e.putAll(env);
        Run r = installOnLinux(e);
        assertEquals(0, r.code(), shell + ": " + r.output());
        return r.output();
    }

    static final String VULKAN = "libvulkan.so.1", ROCM = "https://fornax4j.org/docs/platforms/#linux-amd-with-rocm";

    @Test
    void checksTheGpuInZsh() throws Exception {
        // zsh fails a glob that matches nothing, and doesn't split $gpus, unless the script runs it as sh
        withZsh();
        String none = gpuAdvice(null, List.of(), VULKAN);
        assertFalse(none.contains("GPU:"), none);
        String two = gpuAdvice("0x1002 0x10de", List.of(), VULKAN);
        assertTrue(two.contains("GPU:     AMD, NVIDIA"), two);
        assertTrue(two.contains("No Vulkan driver for the AMD GPU"), two);
        assertTrue(two.contains("No Vulkan driver for the NVIDIA GPU"), two);
        // and finds a driver, in a folder XDG_DATA_DIRS names among others
        String found = gpuAdvice("0x10de", List.of("/data/share/vulkan/icd.d/nvidia_icd.json"), VULKAN,
                Map.of("XDG_DATA_DIRS", "/usr/share:/data/share"));
        assertTrue(found.contains("GPU:     NVIDIA"), found);
        assertFalse(found.contains("No Vulkan driver") || found.contains("bad substitution"), found);
    }

    /** What everyShellSaysTheSame runs the script with, where it's on PATH: sh first, which the rest must match. */
    static final List<String> SHELLS =
            List.of("sh", "dash", "bash --posix", "bash", "zsh", "zsh -s", "busybox sh", "mksh");

    /** A machine gpuAdvice sets up and runs the script on, and what sh must say there. */
    record Case(String name, Callable<String> run, Predicate<String> right) {}

    @Test
    void everyShellSaysTheSame() throws Exception {
        // zsh, even as sh, once stopped at a nested ${HOME:-} in a list it split with IFS=: (a bad substitution), and
        // before that at a glob that matched nothing
        List<Case> cases = List.of(
                new Case("no GPU card", () -> gpuAdvice(null, List.of(), VULKAN), out -> !out.contains("GPU:")),
                new Case("two GPUs and a connector", () -> gpuAdvice("0x1002 0x10de", List.of(), VULKAN),
                        out -> out.contains("GPU:     AMD, NVIDIA") && out.contains("No Vulkan driver for the AMD GPU")
                                && out.contains("No Vulkan driver for the NVIDIA GPU")),
                new Case("a driver in a folder with a space, among XDG_DATA_DIRS", () -> gpuAdvice("0x10de",
                        List.of("/opt/a b/vulkan/icd.d/nvidia_icd.json"), VULKAN,
                        Map.of("XDG_DATA_DIRS", "/usr/local/share::/opt/a b:/srv/share")),
                        out -> out.contains("GPU:     NVIDIA") && !out.contains("No Vulkan driver")),
                // split unquoted, /u* was a glob, which matched /usr and never the folder of that name
                new Case("a driver in a folder with a glob character, last in XDG_DATA_DIRS before a colon",
                        () -> gpuAdvice("0x10de", List.of("/u*/vulkan/icd.d/nvidia_icd.json"), VULKAN,
                                Map.of("XDG_DATA_DIRS", "/srv/share:/u*:")),
                        out -> out.contains("GPU:     NVIDIA") && !out.contains("No Vulkan driver")),
                new Case("drivers in HOME's folders, with no XDG_* set", () -> gpuAdvice("0x1002 0x10de",
                        List.of(home + "/.config/vulkan/icd.d/radeon_icd.json",
                                home + "/.local/share/vulkan/icd.d/nvidia_icd.json"), VULKAN),
                        out -> out.contains("GPU:     AMD, NVIDIA") && !out.contains("No Vulkan driver")),
                new Case("no Vulkan loader", () -> gpuAdvice("0x1002", List.of(), "libm.so.6"),
                        out -> out.contains("No Vulkan loader (libvulkan.so.1) found")));
        List<String> shells = SHELLS.stream().filter(s -> shellThere(s.split(" ")[0])).toList();
        for (Case c : cases) {
            String first = null;
            for (String s : shells) {
                shell = s;
                try (Stream<Path> all = Files.walk(home)) {   // a new install each time, in the same place
                    all.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                }
                Files.createDirectories(home);
                String out = c.run().call(), what = s + ", " + c.name() + ":\n" + out;
                for (String error : List.of("bad substitution", "no matches found", "parameter not set", "unbound")) {
                    assertFalse(out.contains(error), what);
                }
                String last = out.strip().lines().reduce((a, b) -> b).orElseThrow();
                assertTrue(last.contains("fornax chat qwen3-4b"), what);   // the PATH and first-run advice
                // gpuAdvice's folders have a number in their names that differs from run to run
                String normal = out.replace(tmp.toString(), "<tmp>").replaceAll("<tmp>/(root|bin)\\d+", "<tmp>/$1");
                if (first == null) {
                    assertTrue(c.right().test(out), what);
                    first = normal;
                } else {
                    assertEquals(first, normal, what);
                }
            }
        }
    }

    @Test
    void tellsAnAmdGpuAboutRocm() throws Exception {
        String without = gpuAdvice("0x1002", List.of("radeon_icd.x86_64.json"), VULKAN);
        assertTrue(without.contains("GPU:     AMD"), without);
        assertTrue(without.contains("fornax runs on Vulkan here. ROCm is faster for long video, and you build its engines yourself: " + ROCM), without);
        assertFalse(without.contains("No Vulkan driver"), without);
        String with = gpuAdvice("0x1002", List.of("radeon_icd.x86_64.json"), VULKAN + " libamdhip64.so.7");
        assertTrue(with.contains("ROCm is installed too."), with);
        assertTrue(with.contains(ROCM), with);
    }

    @Test
    void saysWhichVulkanDriverIsMissing() throws Exception {
        String software = gpuAdvice("0x1002", List.of("lvp_icd.x86_64.json"), VULKAN);   // Mesa's software driver is no GPU's
        assertTrue(software.contains("No Vulkan driver for the AMD GPU found"), software);
        assertTrue(gpuAdvice("0x10de", List.of(), VULKAN).contains("No Vulkan driver for the NVIDIA GPU found: install NVIDIA's own"));
        assertFalse(gpuAdvice("0x10de", List.of("nvidia_icd.json"), VULKAN).contains("No Vulkan driver"));
        assertTrue(gpuAdvice("0x8086", List.of("radeon_icd.json"), VULKAN).contains("No Vulkan driver for the Intel GPU found"));
        String intel = gpuAdvice("0x8086", List.of("intel_icd.x86_64.json"), VULKAN);
        assertFalse(intel.contains("No Vulkan driver") || intel.contains("ROCm"), intel);
    }

    @Test
    void saysNothingOfAGpuItCantSee() throws Exception {
        for (String vendor : new String[]{null, "0x1af4"}) {   // none, and a virtual machine's
            String out = gpuAdvice(vendor, List.of(), VULKAN);
            assertFalse(out.contains("GPU:") || out.contains("ROCm") || out.contains("No Vulkan"), out);
        }
    }

    @Test
    void theLoaderComesBeforeTheDriver() throws Exception {
        String out = gpuAdvice("0x1002", List.of(), "libm.so.6");
        assertTrue(out.contains("No Vulkan loader (libvulkan.so.1) found"), out);
        assertTrue(out.contains("https://fornax4j.org/docs/gpu-drivers/"), out);
        assertFalse(out.contains("ROCm"), out);
    }

    @Test
    void doesntSayItRunsOnAVulkanDriverThatIsMissing() throws Exception {
        for (String libraries : List.of(VULKAN, VULKAN + " libamdhip64.so.7")) {
            String out = gpuAdvice("0x1002", List.of(), libraries);
            assertTrue(out.contains("No Vulkan driver for the AMD GPU found"), out);
            assertFalse(out.contains("runs on Vulkan"), out);
        }
    }

    @Test
    void knowsEveryGpusDriver() throws Exception {
        for (String icd : List.of("0x1002 amd_icd64.json", "0x1002 amd_pro_icd64.json", "0x10de nvidia_icd.x86_64.json",
                "0x10de nouveau_icd.x86_64.json", "0x8086 intel_hasvk_icd.x86_64.json")) {
            String[] vendorAndFile = icd.split(" ");
            String out = gpuAdvice(vendorAndFile[0], List.of(vendorAndFile[1]), VULKAN);
            assertTrue(out.contains("GPU:     "), out);
            assertFalse(out.contains("No Vulkan driver"), icd + ": " + out);
        }
        String hybrid = gpuAdvice("0x8086 0x10de 0x8086", List.of("intel_icd.x86_64.json"), VULKAN);
        assertTrue(hybrid.contains("GPU:     Intel, NVIDIA\n"), hybrid);
        assertTrue(hybrid.contains("No Vulkan driver for the NVIDIA GPU"), hybrid);
        assertFalse(hybrid.contains("No Vulkan driver for the Intel GPU"), hybrid);
    }

    @Test
    void findsADriverWhereverTheVulkanLoaderLooks() throws Exception {
        for (String dir : List.of("/etc", "/usr/local/share", "/usr/local/etc", "/etc/xdg", "/run/opengl-driver/share",
                "/usr/lib/x86_64-linux-gnu/GL", home + "/.local/share", home + "/.config", "/data dir/share", "/conf")) {
            String out = gpuAdvice("0x10de", List.of(dir + "/vulkan/icd.d/nvidia_icd.json"), VULKAN,
                    Map.of("XDG_DATA_DIRS", "/usr/share:/data dir/share", "XDG_CONFIG_DIRS", "/conf"));
            assertFalse(out.contains("No Vulkan driver"), dir + ": " + out);
        }
        for (String name : List.of("VK_DRIVER_FILES", "VK_ICD_FILENAMES", "VK_ADD_DRIVER_FILES")) {
            String out = gpuAdvice("0x10de", List.of(), VULKAN, Map.of(name, "/opt/my.json"));
            assertFalse(out.contains("No Vulkan driver"), name + ": " + out);
        }
        // but not in /vulkan/icd.d, which an empty folder in a list (:: in it, or a colon at either end) would name
        String empty = gpuAdvice("0x10de", List.of("/vulkan/icd.d/nvidia_icd.json"), VULKAN,
                Map.of("XDG_DATA_DIRS", ":/usr/share::/srv/share:", "XDG_CONFIG_DIRS", ""));
        assertTrue(empty.contains("No Vulkan driver for the NVIDIA GPU"), empty);
    }

    @Test
    void saysNothingOfTheLoaderWhenLdconfigCantSay() throws Exception {
        String out = gpuAdvice("0x1002", List.of("radeon_icd.x86_64.json"), "");   // musl's has no -p and lists nothing
        assertTrue(out.contains("GPU:     AMD"), out);
        assertFalse(out.contains("No Vulkan"), out);
        // and no ldconfig at all; the script's /sbin/ldconfig and /usr/sbin/ldconfig are out of a test's reach
        Path script = Path.of(System.getProperty("fornax.install.script", "../website/public/install.sh"));
        Path bare = Files.writeString(tmp.resolve("bare.sh"), Files.readString(script)
                .replace("/sbin/ldconfig", "/nowhere/ldconfig").replace("/usr/nowhere/ldconfig", "/nowhere/ldconfig"));
        String path = pathWithout("no-ldconfig", "ldconfig", "uname").toString();
        script(Path.of(path, "uname"), "case $1 in -s) echo Linux ;; *) echo x86_64 ;; esac\n");
        Run none = install(bare, Map.of("PATH", path, "FORNAX_TEST_ROOT", tmp.resolve("empty").toString()));
        assertEquals(0, none.code(), none.output());
        assertFalse(none.output().contains("No Vulkan"), none.output());
    }

    // ---- the shared server's places, kept on upgrade (#1261) ----

    /** The user's shared-server.properties, under the harness's account home (never the real ~/.config). */
    Path userConfig() { return home.resolve(".config/fornax4j/shared-server.properties"); }

    /** The locations the shared server resolves from that file, with no machine's config: what install.sh kept. */
    org.fornax4j.api.SharedLocations resolved() {
        return org.fornax4j.api.SharedLocations.resolve(tmp.resolve("no-etc"), userConfig().getParent(), "Linux",
                home.toString());
    }

    @Test
    void recordsTheModelCacheHfHomeNames() throws Exception {
        Path hf = tmp.resolve("hf");
        Run r = installOnLinux(Map.of("HF_HOME", hf.toString()));
        assertEquals(0, r.code(), r.output());
        assertEquals("model-cache = " + hf + "\n", Files.readString(userConfig()));
        assertEquals("600", mode(userConfig()));
        assertEquals("700", mode(userConfig().getParent()));
        assertTrue(r.output().contains("Recorded model-cache = " + hf + " in " + userConfig()), r.output());
        // and the shared server takes it: HF_HOME's cache, read as before
        assertEquals(hf, resolved().modelCache());
        assertEquals(hf.resolve("hub"), resolved().hubCache());
    }

    @Test
    void recordsTheModelCacheHfHubCacheNamesOverHfHome() throws Exception {
        Path models = tmp.resolve("models");
        Run r = installOnLinux(Map.of("HF_HUB_CACHE", models.resolve("hub") + "/", "HF_HOME", tmp.resolve("hf").toString()));
        assertEquals(0, r.code(), r.output());
        assertEquals("model-cache = " + models + "\n", Files.readString(userConfig()), "the Hugging Face home of the hub");
        assertEquals(models.resolve("hub"), resolved().hubCache());
    }

    @Test
    void recordsNoModelCacheForAHubCacheThatIsntAHomesHub() throws Exception {
        Run r = installOnLinux(Map.of("HF_HUB_CACHE", tmp.resolve("models").toString()));
        assertEquals(0, r.code(), r.output());
        assertFalse(Files.exists(userConfig()), r.output());
        assertTrue(r.output().contains("HF_HUB_CACHE is " + tmp.resolve("models") + ", which the shared server no longer "
                + "reads"), r.output());
    }

    @Test
    void recordsNoModelCacheThatIsTheDefault() throws Exception {
        Run r = installOnLinux(Map.of("HF_HOME", home.resolve(".cache/huggingface").toString()));
        assertEquals(0, r.code(), r.output());
        assertFalse(Files.exists(userConfig()), r.output());
        assertFalse(r.output().contains("Recorded"), r.output());
    }

    @Test
    void recordsNoModelCacheAConfigNamesAlready() throws Exception {
        Files.createDirectories(userConfig().getParent());
        Files.writeString(userConfig(), "model-cache: /mine\n");
        Run r = installOnLinux(Map.of("HF_HOME", tmp.resolve("hf").toString()));
        assertEquals(0, r.code(), r.output());
        assertEquals("model-cache: /mine\n", Files.readString(userConfig()), "the user's own, as it was");

        // the machine's names it: it wins, and the user's file isn't made
        Files.delete(userConfig());
        Path etc = Files.createDirectories(tmp.resolve("root/etc/fornax4j"));
        Files.writeString(etc.resolve("shared-server.properties"), "model-cache = /srv/models\nallow-user-config = true\n");
        Run machine = installOnLinux(Map.of("HF_HOME", tmp.resolve("hf").toString(),
                "FORNAX_TEST_ROOT", tmp.resolve("root").toString()));
        assertEquals(0, machine.code(), machine.output());
        assertFalse(Files.exists(userConfig()), machine.output());
    }

    @Test
    void recordsNothingWhereTheMachinesConfigReadsNoUsers() throws Exception {
        Path etc = Files.createDirectories(tmp.resolve("root/etc/fornax4j"));
        Files.writeString(etc.resolve("shared-server.properties"), "data-dir = /srv/data\n");
        Run r = installOnLinux(Map.of("HF_HOME", tmp.resolve("hf").toString(),
                "FORNAX_TEST_ROOT", tmp.resolve("root").toString()));
        assertEquals(0, r.code(), r.output());
        assertFalse(Files.exists(userConfig()), r.output());
        assertTrue(r.output().contains("doesn't let your own config set it (allow-user-config)"), r.output());
    }

    @Test
    void recordsTheDataDirXdgDataHomeHeld() throws Exception {
        Path xdg = tmp.resolve("xdg");
        Files.createDirectories(xdg.resolve("fornax/server"));
        Run r = installOnLinux(Map.of("XDG_DATA_HOME", xdg + "/"));
        assertEquals(0, r.code(), r.output());
        assertEquals("data-dir = " + xdg.resolve("fornax/server") + "\n", Files.readString(userConfig()));
        assertTrue(r.output().contains("Recorded data-dir = " + xdg.resolve("fornax/server")), r.output());
        assertEquals(xdg.resolve("fornax/server"), resolved().dataDir(), "its pins, where they were");
        assertTrue(Files.isDirectory(xdg.resolve("fornax/server")), "nothing moved");
    }

    @Test
    void recordsNoDataDirXdgDataHomeNeverHeld() throws Exception {
        Path xdg = Files.createDirectories(tmp.resolve("xdg"));
        Run r = installOnLinux(Map.of("XDG_DATA_HOME", xdg.toString()));
        assertEquals(0, r.code(), r.output());
        assertFalse(Files.exists(userConfig()), r.output());
        // nor the default itself
        Files.createDirectories(data().resolve("server"));
        Run same = installOnLinux(Map.of("XDG_DATA_HOME", home.resolve(".local/share").toString()));
        assertEquals(0, same.code(), same.output());
        assertFalse(Files.exists(userConfig()), same.output());
    }

    @Test
    void keepsTheUsersKeysAndEscapesABackslash() throws Exception {
        Files.createDirectories(userConfig().getParent());
        String mine = "# mine\nmodel-dirs = /comfy";   // no newline at its end
        Files.writeString(userConfig(), mine);
        Path hf = tmp.resolve("a\\b");
        Path xdg = tmp.resolve("xdg");
        Files.createDirectories(xdg.resolve("fornax/server"));
        Run r = installOnLinux(Map.of("HF_HOME", hf.toString(), "XDG_DATA_HOME", xdg.toString()));
        assertEquals(0, r.code(), r.output());
        assertEquals(mine + "\nmodel-cache = " + hf.toString().replace("\\", "\\\\") + "\ndata-dir = "
                + xdg.resolve("fornax/server") + "\n", Files.readString(userConfig()));
        assertEquals(hf, resolved().modelCache(), "read back as written");
        assertEquals(List.of(Path.of("/comfy")), resolved().modelDirs());

        // run again: both named now, nothing added
        Run again = installOnLinux(Map.of("HF_HOME", hf.toString(), "XDG_DATA_HOME", xdg.toString()));
        assertEquals(0, again.code(), again.output());
        assertFalse(again.output().contains("Recorded"), again.output());
        assertEquals(3, Files.readString(userConfig()).lines().filter(l -> l.contains(" = ")).count());
    }
}
