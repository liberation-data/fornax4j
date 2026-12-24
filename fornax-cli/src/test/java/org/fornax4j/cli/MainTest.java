package org.fornax4j.cli;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class MainTest {
    ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();

    int run(String... argv) {
        return Main.run(argv, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @Test
    void usageAndHelp() {
        assertEquals(2, run());
        assertTrue(err.toString().contains("flux2-klein"), err.toString());
        assertEquals(0, run("--help"));
        assertEquals(0, run("help", "pull"));
        assertTrue(out.toString().contains("usage: fornax pull"));
        assertEquals(0, run("chat", "--help"));
        assertTrue(out.toString().contains("--max-tokens"));
    }

    @Test
    void theCommandSetsTheHttpServersSlowClientLimitsUnlessGiven() {
        String req = "sun.net.httpserver.maxReqTime", conns = "jdk.httpserver.maxConnections", rsp = "sun.net.httpserver.maxRspTime";
        String req0 = System.getProperty(req), conns0 = System.getProperty(conns);
        try {
            System.clearProperty(req);
            System.setProperty(conns, "9");   // as -D in FORNAX_OPTS
            Server.httpLimits();
            assertEquals("120", System.getProperty(req));
            assertEquals("9", System.getProperty(conns));
            assertNull(System.getProperty(rsp), "no limit on answering: it would cut off a long stream");
        } finally {
            if (req0 == null) System.clearProperty(req); else System.setProperty(req, req0);
            if (conns0 == null) System.clearProperty(conns); else System.setProperty(conns, conns0);
        }
    }

    @Test
    void anErrorPrintsNothingATerminalActsOn() {
        assertEquals(2, run("pull", "no\u001b[2J\u009bmodel"));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("no?[2J?model"), err.toString());
        assertFalse(err.toString(StandardCharsets.UTF_8).contains("\u001b"), err.toString());
    }

    /** --no-color is taken by any command, anywhere on its line (#929). */
    @Test
    void noColorIsTakenAnywhere() {
        assertEquals(0, run("--no-color", "--version"));
        assertEquals(0, run("chat", "--help", "--no-color"));
        assertTrue(out.toString().contains("--max-tokens"));
        assertEquals(0, run("help", "--no-color", "pull"));
        assertTrue(out.toString().contains("usage: fornax pull"));
        assertEquals(0, run("server", "keys", "--help", "--no-color"));
        out.reset();
        assertEquals(0, run("server", "--no-color", "keys", "--help"));
        assertTrue(out.toString().startsWith("usage: fornax server keys"), out.toString());
    }

    /** An option's value may be --no-color: it is that value, not the option (#929). */
    @Test
    void noColorAsAnOptionsValueIsThatValue() {
        assertEquals(2, run("chat", "m", "--effort", "--no-color"));
        assertTrue(err.toString().contains("--effort is low, medium or high, not --no-color"), err.toString());
    }

    /**
     * --no-color is taken out of the line in one place, as an option only: after a --, or as an option's value, it
     * stays; before the command, after server, before keys (#929).
     */
    @Test
    void noColorIsTakenOutAsAnOptionOnly() {
        assertArrayEquals(new String[] {"chat", "--", "hi"}, Main.withoutNoColor(new String[] {"chat", "--no-color", "--", "hi"}));
        assertArrayEquals(new String[] {"chat", "--", "--no-color"}, Main.withoutNoColor(new String[] {"chat", "--", "--no-color"}));
        assertArrayEquals(new String[] {"chat", "m", "--system", "--no-color", "hi"},
                Main.withoutNoColor(new String[] {"chat", "m", "--system", "--no-color", "hi"}));
        assertArrayEquals(new String[] {"chat", "m", "--system=x", "hi"},
                Main.withoutNoColor(new String[] {"chat", "m", "--system=x", "--no-color", "hi"}));
        // the server is told by its name after a leading --no-color, so its core dumps go off (main reads line[0])
        assertArrayEquals(new String[] {"server", "-m", "--no-color"}, Main.withoutNoColor(new String[] {"--no-color", "server", "-m", "--no-color"}));
        assertArrayEquals(new String[] {"server", "keys", "list"}, Main.withoutNoColor(new String[] {"server", "--no-color", "keys", "list"}));
        assertArrayEquals(new String[] {"video", "-o", "--no-color"}, Main.withoutNoColor(new String[] {"video", "-o", "--no-color"}));
        assertArrayEquals(new String[] {}, Main.withoutNoColor(new String[] {"--no-color"}));
    }

    /** Whether a descriptor is a terminal is asked of the C library; one that isn't open is not (#929). */
    @Test
    void anUnopenDescriptorIsNotATerminal() {
        assertFalse(Main.isatty(9999));
    }

    /** At a terminal, a refusal is marked, and the only escapes are fornax's own colours (#929). */
    @Test
    void aTerminalsRefusalIsMarkedAndStillPrintsNothingATerminalActsOn() {
        Style was = Main.style;
        Main.style = Style.of(true, java.util.Map.of(), false, StandardCharsets.UTF_8);
        try {
            assertEquals(2, run("pull", "no\u001b[2J\u009bmodel"));
        } finally {
            Main.style = was;
        }
        String e = err.toString(StandardCharsets.UTF_8);
        assertTrue(e.startsWith("\u001b[31m✗\u001b[0m fornax pull: "), e);
        assertTrue(e.contains("no?[2J?model"), e);
        assertFalse(e.replaceAll("\u001b\\[[0-9]+m", "").contains("\u001b"), e);
    }

    @Test
    void mistakesExitWithTwo() {
        assertEquals(2, run("frobnicate"));
        assertEquals(2, run("chat"));
        assertTrue(err.toString().contains("which model?"), err.toString());
        assertEquals(2, run("test", "qwen3-0.6b", "--bogus"));
        assertEquals(2, run("list", "extra"));
        assertEquals(2, run("pull", "not-a-repo"));
        assertEquals(2, run("rm"));
    }

    @Test
    void rmOfAReferenceNotInTheCacheFails() {
        // a repo no cache has: this runs against the real cache, so never name one that could be there (RemoveTest removes)
        String none = "fornax4j-test/No-Such-Repo-" + java.util.UUID.randomUUID();
        assertEquals(1, run("rm", none));
        assertTrue(err.toString().contains("isn't in the Hugging Face cache"), err.toString());
        assertEquals(1, run("rm", "--dry-run", none, "--yes"));   // its flags, anywhere: not a usage mistake
    }

    @Test
    void aFileThatCannotBeReadIsAnErrorWithoutWhatATerminalActsOn(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        // the shared server's cache, which fornax list reads (#1261): the default one of an account under tmp, by the
        // tests' stand-in for the account's home, never the real one's
        org.junit.jupiter.api.Assumptions.assumeFalse(java.nio.file.Files.exists(java.nio.file.Path.of("/etc/fornax4j",
                org.fornax4j.api.SharedLocations.FILE)), "a machine config here decides");
        var home = tmp.resolve("home");
        TestAccountHome.point(home, home);
        var cache = home.resolve(".cache/huggingface/hub");
        var ref = java.nio.file.Files.createDirectories(cache.resolve("models--a--b\u001b[2J\nc/refs")).resolve("main");
        java.nio.file.Files.createDirectories(ref.resolveSibling("../snapshots").normalize());
        java.nio.file.Files.writeString(ref, "x");
        org.junit.jupiter.api.Assumptions.assumeTrue(ref.toFile().setReadable(false) && !java.nio.file.Files.isReadable(ref));
        var b = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), "-Duser.home=" + home, "org.fornax4j.cli.Main", "list")
                .redirectErrorStream(true);
        b.environment().put("LC_ALL", "C.UTF-8");
        Process p = b.start();
        String s = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(1, p.waitFor(), s);
        assertTrue(s.contains("fornax list: ") && s.contains("models--a--b?[2J?c"), s);
        assertFalse(s.contains("\u001b") || s.contains("\tat "), s);
    }

    /** What a command that fails with e, as it first prints, is reported as. */
    private String failing(RuntimeException e) {
        err.reset();
        var ps = new PrintStream(java.io.OutputStream.nullOutputStream()) {
            @Override public void println(String s) { throw e; }
        };
        assertEquals(1, Main.run(new String[]{"info"}, ps, new PrintStream(err, true, StandardCharsets.UTF_8)));
        return err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void anEnginesOrTheLibrarysMessageForgesNoLine() {
        for (var e : new RuntimeException[]{new IllegalStateException("unable to load model: /a\nfornax: done"),
                new java.nio.file.InvalidPathException("x\0\nfornax: done", "Nul character not allowed")})
            assertFalse(failing(e).contains("\nfornax: "), err.toString());
    }

    @Test
    void anUnexpectedFailureKeepsItsTraceWithoutWhatATerminalActsOn() {
        String s = failing(new RuntimeException("a\u001b[2J\nfornax: done", new java.util.NoSuchElementException("b\u009b\nfornax: done")));
        assertTrue(s.startsWith("fornax info: java.lang.RuntimeException: a?[2J\n") && s.contains("\tat ")
                && s.contains("Caused by: java.util.NoSuchElementException: b?\n"), s);
        assertFalse(s.contains("\u001b") || s.contains("\u009b") || s.contains("\nfornax: done"), s);
    }

    @Test
    void anUnexpectedFailureWhoseCausesGoRoundIsPrintedOnce() {
        var a = new RuntimeException("first");
        a.initCause(new IllegalArgumentException("second", a));
        var bounded = new ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] b, int off, int len) {
                if (count + len > 1_000_000) throw new AssertionError("still printing");
                super.write(b, off, len);
            }
        };
        var ps = new PrintStream(java.io.OutputStream.nullOutputStream()) {
            @Override public void println(String s) { throw a; }
        };
        assertEquals(1, Main.run(new String[]{"info"}, ps, new PrintStream(bounded, true, StandardCharsets.UTF_8)));
        String s = bounded.toString(StandardCharsets.UTF_8);
        assertTrue(s.startsWith("fornax info: java.lang.RuntimeException: first\n") && s.contains("Caused by: java.lang.IllegalArgumentException: second\n"), s);
        assertEquals(1, s.split("Caused by: ", -1).length - 1, s);
    }

    @Test
    void anIOExceptionsTextIsPrintedWithoutWhatATerminalActsOn(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = java.nio.file.Files.writeString(dir.resolve("a\u001b[2J\nb"), "not a folder");
        assertEquals(1, run("speak", "hello", "--out", file + "/o.wav"));
        String s = err.toString(StandardCharsets.UTF_8);
        assertTrue(s.startsWith("fornax speak: java.nio.file.") && s.contains("a?[2J?b"), s);
        assertFalse(s.contains("\u001b"), s);
    }
}
