package org.fornax4j.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * bin/fornax from the installed distribution ({@code installDist}, which the test task runs first): as it ships, reached
 * through a symlink on PATH, and rendered the way an installer such as Fornax Studio renders it, with its own java, jars
 * folder and natives folder.
 */
@DisabledOnOs(OS.WINDOWS)
class LauncherTest {
    @TempDir Path tmp;

    static Path install() { return Path.of(System.getProperty("fornax.cli.install", "build/install/fornax-cli")); }

    static String java() { return ProcessHandle.current().info().command().orElse("java"); }

    record Run(int code, String output) {}

    Run run(Path launcher, Map<String, String> env, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(launcher.toString()));
        cmd.addAll(List.of(args));
        var pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().remove("FORNAX_JAVA");
        pb.environment().remove("FORNAX_CLI_LIB");
        pb.environment().remove("FORNAX_LIBRARY_PATH");
        pb.environment().put("JAVA_HOME", Path.of(java()).getParent().getParent().toString());
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Run(p.waitFor(), out);
    }

    @Test
    void runsAsShippedAndThroughASymlink() throws Exception {
        Path fornax = install().resolve("bin/fornax");
        assertTrue(Files.isExecutable(fornax), fornax + " is executable");
        Run r = run(fornax, Map.of(), "--version");
        assertEquals(0, r.code(), r.output());
        assertTrue(r.output().startsWith("fornax "), r.output());

        Path onPath = Files.createDirectories(tmp.resolve("bin")).resolve("fornax");
        Files.createSymbolicLink(onPath, fornax.toAbsolutePath());
        assertEquals(0, run(onPath, Map.of(), "--version").code());
    }

    @Test
    void runsRenderedWithAnAppsJavaJarsAndNatives() throws Exception {
        Path natives = Files.createDirectories(tmp.resolve("natives"));
        Path rendered = render(Map.of("@FORNAX_JAVA@", java(), "@FORNAX_CLI_LIB@", install().resolve("lib").toAbsolutePath().toString(),
                "@FORNAX_LIBRARY_PATH@", natives.toString()));
        Run r = run(rendered, Map.of("JAVA_HOME", "/nonexistent"), "info");
        assertEquals(0, r.code(), r.output());
        assertTrue(r.output().contains("Natives   searched " + natives), r.output());
        assertTrue(r.output().contains(java().replaceAll("/bin/java$", "")), r.output());

        // the environment still wins over what was rendered
        Run bad = run(rendered, Map.of("FORNAX_JAVA", "/nonexistent/java"), "--version");
        assertEquals(1, bad.code(), bad.output());
        assertTrue(bad.output().contains("Java 22 or newer"), bad.output());
    }

    /**
     * A Java written into the launcher (install.sh writes the one it found) that is gone since: JAVA_HOME doesn't
     * pick another, so the message says to install again or set FORNAX_JAVA, not to set JAVA_HOME.
     */
    @Test
    void saysWhenTheJavaWrittenInIsGone() throws Exception {
        Path rendered = render(Map.of("@FORNAX_JAVA@", tmp.resolve("gone/bin/java").toString()));
        Run r = run(rendered, Map.of(), "--version");
        assertEquals(1, r.code(), r.output());
        assertTrue(r.output().contains("written into this launcher"), r.output());
        assertTrue(r.output().contains("FORNAX_JAVA"), r.output());
        assertFalse(r.output().contains("set JAVA_HOME"), r.output());
    }

    /**
     * HF_ENDPOINT may hold a user and password: fornax info shows the Hub without them, and of a value it can't use
     * says what is wrong with it, without repeating it or failing.
     */
    @Test
    void infoShowsNoPasswordOfTheEndpoint() throws Exception {
        String password = "pa55-in-the-endpoint";
        Path fornax = install().resolve("bin/fornax");
        Run r = run(fornax, Map.of("HF_ENDPOINT", "https://someone:" + password + "@hub.example:8443/m/"), "info");
        assertEquals(0, r.code(), r.output());
        assertTrue(r.output().contains("Hub       https://hub.example:8443/m,"), r.output());
        var refusals = Map.of("someone:" + password + "@hub.example", "Hub       unusable: HF_ENDPOINT has no host",
                "https://someone:" + password + "@hub example", "Hub       unusable: HF_ENDPOINT isn't a URL");
        for (var bad : refusals.entrySet()) {
            r = run(fornax, Map.of("HF_ENDPOINT", bad.getKey()), "info");
            assertEquals(0, r.code(), r.output());
            assertFalse(r.output().contains(password), r.output());
            assertTrue(r.output().contains(bad.getValue()), r.output());
        }
    }

    @Test
    void saysWhenTheJarsAreMissing() throws Exception {
        Path rendered = render(Map.of("@FORNAX_CLI_LIB@", tmp.resolve("nowhere").toString()));
        Run r = run(rendered, Map.of(), "--version");
        assertEquals(1, r.code());
        assertTrue(r.output().contains("FORNAX_CLI_LIB"), r.output());
    }

    /**
     * The launcher passes its own real path, as one argument, however its folder is named, for fornax server --detach
     * to start its server through it; and turns FORNAX_DETACHED_CHILD into the child property, given to no process it
     * starts. A java that prints what it is given shows both.
     */
    @Test
    void passesItsOwnPathAndTurnsTheChildVariableIntoAProperty() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("a b*[x]"));
        Files.createDirectories(home.resolve("lib"));
        Path fornax = Files.copy(install().resolve("bin/fornax"), Files.createDirectories(home.resolve("bin"))
                .resolve("fornax"));
        Files.setPosixFilePermissions(fornax, PosixFilePermissions.fromString("rwx------"));
        Path onPath = Files.createDirectories(tmp.resolve("on path")).resolve("fornax");
        Files.createSymbolicLink(onPath, fornax);
        Path java = Files.writeString(tmp.resolve("java"), """
                #!/bin/sh
                for a in "$@"; do printf '[%s]\\n' "$a"; done
                printf 'env [%s]\\n' "${FORNAX_DETACHED_CHILD-unset}"
                """);
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwx------"));
        String self = "[-D" + Detach.LAUNCHER_PROPERTY + "=" + fornax.toRealPath() + "]";
        String child = "[-D" + Detach.CHILD_PROPERTY + "=true]";

        Run r = run(onPath, Map.of("FORNAX_JAVA", java.toString(), Detach.CHILD_ENV, "1"), "server");
        assertEquals(0, r.code(), r.output());
        List<String> lines = r.output().lines().toList();
        assertTrue(lines.contains(self), r.output());
        assertEquals(lines.indexOf(self) + 1, lines.indexOf(child), r.output());
        assertTrue(lines.contains("env [unset]"), r.output());

        Run plain = run(onPath, Map.of("FORNAX_JAVA", java.toString()), "chat");
        assertTrue(plain.output().lines().toList().contains(self), plain.output());
        assertFalse(plain.output().contains(Detach.CHILD_PROPERTY), plain.output());
    }

    /**
     * The shared server's library path on macOS comes as FORNAX_DYLD_LIBRARY_PATH, as macOS takes DYLD_* out of
     * /bin/sh's environment: the launcher exports it as DYLD_LIBRARY_PATH for java; without it, sets none. The stand-in
     * for java is a Java source file run by this JVM's java, as a real one is: macOS takes DYLD_* out of a protected
     * binary's environment too, such as a {@code #!/bin/sh} stand-in's, and kills a copy of one run from elsewhere,
     * while java keeps them (#1281).
     */
    @Test
    void exportsTheMacLibraryPathForJava() throws Exception {
        String self = java();
        assumeFalse(self.chars().anyMatch(Character::isWhitespace), "a #! line can't name " + self);
        Path java = Files.writeString(tmp.resolve("java"), "#!" + self + " --source " + Runtime.version().feature() + "\n"
                + """
                class Dyld {
                    public static void main(String[] args) {
                        String v = System.getenv("DYLD_LIBRARY_PATH");
                        System.out.println("dyld [" + (v == null ? "unset" : v) + "]");
                    }
                }
                """);
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwx------"));
        Path fornax = install().resolve("bin/fornax");
        Run r = run(fornax, Map.of("FORNAX_JAVA", java.toString(), "FORNAX_DYLD_LIBRARY_PATH", "/opt/a b:/opt/c"),
                "server");
        assertEquals(0, r.code(), r.output());
        assertTrue(r.output().lines().toList().contains("dyld [/opt/a b:/opt/c]"), r.output());
        Run none = run(fornax, Map.of("FORNAX_JAVA", java.toString()), "server");
        assertTrue(none.output().lines().toList().contains("dyld [unset]"), none.output());
    }

    /** bin/fornax with placeholders replaced, as an installer writes it into a folder on PATH. */
    Path render(Map<String, String> values) throws IOException {
        String text = Files.readString(install().resolve("bin/fornax"));
        for (var e : values.entrySet()) {
            assertTrue(text.contains("'" + e.getKey() + "'"), e.getKey());
            text = text.replace(e.getKey(), e.getValue());
        }
        Path out = Files.createDirectories(tmp.resolve("local-bin")).resolve("fornax");
        Files.writeString(out, text);
        Files.setPosixFilePermissions(out, PosixFilePermissions.fromString("rwxr-xr-x"));
        return out;
    }
}
