package org.fornax4j.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.server.ApiKeys;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** {@code fornax key create|set|revoke|list} and {@code fornax server keys}: what each prints, where, its exit code, and that no key or hash is shown twice. */
class KeysCommandTest {
    @TempDir Path dir;
    ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
    /** Everything printed, to check that no key or hash is in any of it. */
    final List<String> printed = new ArrayList<>();

    int run(String... argv) {
        out.reset();
        err.reset();
        int code = Main.run(argv, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        printed.add(out.toString(StandardCharsets.UTF_8));
        printed.add(err.toString(StandardCharsets.UTF_8));
        return code;
    }

    String out() { return out.toString(StandardCharsets.UTF_8); }

    String err() { return err.toString(StandardCharsets.UTF_8); }

    static String hex(String key) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
    }

    @Test void addPrintsTheKeyOnceRevokeAndListShowNoHash() throws Exception {
        String f = dir.resolve("keys").toString();
        assertEquals(0, run("server", "keys", "add", "laptop", "--file", f));
        String laptop = out().strip();
        assertEquals(laptop + System.lineSeparator(), out(), "the key alone on stdout");
        assertTrue(laptop.matches("fxk_[A-Za-z0-9_-]{43}"), laptop);
        assertEquals("Shown once: store it now." + System.lineSeparator(), err());
        assertEquals(0, run("server", "keys", "add", "ci.runner-2", "--file=" + f));
        String ci = out().strip();

        assertEquals(0, run("server", "keys", "list", "--file", f));
        String today = LocalDate.now().toString();
        assertEquals(List.of("laptop       created " + today, "ci.runner-2  created " + today), out().lines().toList());
        assertEquals("", err());

        assertEquals(0, run("server", "keys", "revoke", "laptop", "--file", f));
        assertTrue(out().startsWith("revoked laptop"), out());
        assertEquals(0, run("server", "keys", "list", "--file", f));
        assertEquals(List.of("ci.runner-2  created " + today), out().lines().toList());
        assertEquals(0, run("server", "keys", "revoke", "ci.runner-2", "--file", f));
        assertEquals(0, run("server", "keys", "list", "--file", f));
        assertEquals("", out());
        assertTrue(err().startsWith("no keys in " + f + ": a server using it refuses every request"), err());

        // the keys were printed once each, by add; nothing else printed has them, or their hashes, or Bearer
        assertEquals(1, printed.stream().filter(p -> p.contains(laptop)).count());
        assertEquals(1, printed.stream().filter(p -> p.contains(ci)).count());
        for (String p : printed) {
            assertFalse(p.contains(hex(laptop)) || p.contains(hex(ci)) || p.contains("sha256") || p.contains("Bearer"), p);
            if (!p.contains(laptop) && !p.contains(ci)) assertFalse(p.contains("fxk_"), p);
        }
    }

    @Test void mistakesAndTheirExitCodes() throws Exception {
        String f = dir.resolve("keys").toString();
        assertEquals(2, run("server", "keys"));
        assertTrue(err().contains("create, set, revoke or list?") && err().contains("usage: fornax key create"), err());
        assertEquals(2, run("server", "keys", "fxk_pasted", "--file", f));   // a key pasted in its place isn't echoed
        assertTrue(err().startsWith("fornax server keys: create, set, revoke or list"), err());
        assertFalse(err().contains("pasted"), err());
        assertEquals(2, run("server", "keys", "add", "--file", f));
        assertTrue(err().contains("add takes one NAME"), err());
        assertEquals(2, run("server", "keys", "add", "a", "b", "--file", f));
        assertEquals(2, run("server", "keys", "add", "Bad Name", "--file", f));
        assertTrue(err().contains("a key's name is 1 to 64 of a-z 0-9 . _ -"), err());
        assertFalse(err().contains("Bad Name"), "a name that may be a pasted key isn't echoed");
        assertEquals(2, run("server", "keys", "add", "fxk_ci", "--file", f));   // a name with the key prefix: in every log line
        assertTrue(err().contains("not with fxk_"), err());
        assertEquals(2, run("server", "keys", "add", "default", "--file", f));
        assertTrue(err().contains("default is --api-key's"), err());
        assertEquals(2, run("server", "keys", "list", "extra", "--file", f));
        assertEquals(2, run("server", "keys", "list", "--frob"));
        assertTrue(err().contains("unknown option --frob"), err());
        assertFalse(Files.exists(Path.of(f)), "nothing written by a mistake");

        assertEquals(1, run("server", "keys", "list", "--file", f));
        assertEquals("fornax server keys: there is no keys file at " + f + " (fornax key create NAME makes one)", err().strip());
        assertEquals(1, run("server", "keys", "revoke", "a", "--file", f));
        assertTrue(err().contains("there is no keys file at"), err());

        assertEquals(0, run("server", "keys", "add", "a", "--file", f));
        assertEquals(1, run("server", "keys", "add", "a", "--file", f));
        assertEquals("fornax server keys: there is already a key of that name in " + f, err().strip());
        assertEquals("", out(), "no key printed for a refused add");
        assertEquals(1, run("server", "keys", "revoke", "b", "--file", f));
        assertEquals("fornax server keys: there is no key of that name in " + f, err().strip());

        Files.writeString(Path.of(f), "garbage\n");
        assertEquals(1, run("server", "keys", "list", "--file", f));
        assertEquals("fornax server keys: line 1: expected NAME sha256:HASH created=DATE [priority=CLASS]", err().strip());
    }

    /** A key that couldn't be printed (stdout closed) is a key nobody has: it isn't left in the file. */
    @Test void aKeyThatCantBePrintedIsntAdded() throws Exception {
        Path f = dir.resolve("keys");
        ApiKeys.add(f, "laptop");
        var closed = new PrintStream(new java.io.OutputStream() {
            @Override public void write(int b) throws java.io.IOException { throw new java.io.IOException("Broken pipe"); }
        }, true, StandardCharsets.UTF_8);
        err.reset();
        int code = Main.run(new String[]{"server", "keys", "add", "phone", "--file", f.toString()}, closed,
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(1, code);
        assertEquals("fornax server keys: couldn't print the key (is stdout closed?), so it wasn't added", err().strip());
        assertEquals(List.of("laptop"), ApiKeys.list(f).stream().map(ApiKeys.Entry::name).toList());
    }

    @Test void theFileComesFromFileOrTheEnvironmentAndIsNeverGuessed() throws Exception {
        Path f = dir.resolve("keys");
        var none = Args.parse(List.of("list"), Keys.OPTIONS, Set.of());
        var e = assertThrows(Args.UsageException.class, () -> Keys.run(none, null, System.out, System.err));
        assertEquals("which keys file? Pass --file FILE (or set FORNAX_KEYS_FILE)", e.getMessage());
        assertThrows(Args.UsageException.class, () -> Keys.run(none, "  ", System.out, System.err));
        var blank = Args.parse(List.of("list", "--file", " "), Keys.OPTIONS, Set.of());
        assertEquals("which keys file? Pass --file FILE (or set FORNAX_KEYS_FILE)",
                assertThrows(Args.UsageException.class, () -> Keys.run(blank, f.toString(), System.out, System.err)).getMessage());
        var add = Args.parse(List.of("add", "laptop"), Keys.OPTIONS, Set.of());
        var o = new ByteArrayOutputStream();
        assertEquals(0, Keys.run(add, f.toString(), new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(new ByteArrayOutputStream())));
        assertEquals(List.of("laptop"), ApiKeys.list(f).stream().map(ApiKeys.Entry::name).toList());
        // --file wins over the environment
        Path other = dir.resolve("other");
        var addOther = Args.parse(List.of("add", "phone", "--file", other.toString()), Keys.OPTIONS, Set.of());
        assertEquals(0, Keys.run(addOther, f.toString(), new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream())));
        assertEquals(1, ApiKeys.list(f).size());
        assertEquals(1, ApiKeys.list(other).size());
    }

    @Test void helpForKeys() {
        assertEquals(0, run("server", "keys", "--help"));
        assertTrue(out().startsWith("usage: fornax key create NAME"), out());
        assertTrue(out().contains("fornax server keys is the same command"), out());
        assertEquals(0, run("help", "server", "keys"));
        assertTrue(out().startsWith("usage: fornax key create NAME"), out());
        assertEquals(0, run("key", "--help"));
        assertTrue(out().startsWith("usage: fornax key create NAME") && out().contains("--priority CLASS"), out());
        assertEquals(0, run("help", "key"));
        assertTrue(out().startsWith("usage: fornax key create NAME"), out());
        assertEquals(0, run("server", "--help"));
        assertTrue(out().contains("--keys FILE") && out().contains("fornax key create"), out());
        assertEquals(0, run("--help"));
        assertTrue(out().contains("key create|set|revoke|list"), out());
    }

    @Test void theServerTakesItsKeysFileAndRefusesABadOneBeforeStarting() throws Exception {
        Path f = dir.resolve("keys");
        assertEquals(1, run("server", "--keys", f.toString(), "--port", "0"));
        assertEquals("fornax server: the API keys file " + f + " doesn't exist", err().strip());
        Files.writeString(f, "default sha256:" + "0".repeat(64) + " created=2026-12-06\n");
        assertEquals(1, run("server", "--keys", f.toString(), "--port", "0"));
        assertTrue(err().strip().endsWith("line 1: the name default is reserved for --api-key's key"), err());
        assertFalse(err().contains("0".repeat(64)), "the hash isn't repeated");
        assertEquals(2, run("server", "--keys", "", "--port", "0"));
        assertTrue(err().contains("--keys needs a file"), err());
    }

    /**
     * The refusals for an unsafe file or directory, by add, revoke and the server's start: each said in words, with
     * the fix, exit code 1, no key printed and nothing written.
     */
    @Test void unsafeFilesAndDirectoriesAreRefusedInWords() throws Exception {
        assumeTrue(java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
                "POSIX links and permissions");
        Path real = Files.writeString(dir.resolve("real"), "");
        Path link = Files.createSymbolicLink(dir.resolve("keys"), real);
        String linked = "fornax server keys: the keys file " + link + " is a symbolic link: pass the file it points to, as "
                + "links to a keys file are refused (a link could send this rewrite to any file)";
        assertEquals(1, run("server", "keys", "add", "a", "--file", link.toString()));
        assertEquals(linked, err().strip());
        assertEquals("", out(), "no key printed");
        assertEquals(1, run("server", "keys", "revoke", "a", "--file", link.toString()));
        assertEquals(linked, err().strip());
        assertEquals("", Files.readString(real));

        Path shared = Files.createDirectories(dir.resolve("shared"));
        Path f = shared.resolve("keys");
        assertEquals(0, run("server", "keys", "add", "a", "--file", f.toString()));
        String before = Files.readString(f);
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwx---"));
        try {
            Path r = shared.toRealPath();
            String refused = "fornax server keys: the keys file's directory " + r + " can be written by group, who could put a "
                    + "link or a file of their own in it: keep the keys file in a directory only its owner can write, such as "
                    + "~/.config/fornax (0700), or chmod g-w " + r;
            assertEquals(1, run("server", "keys", "add", "b", "--file", f.toString()));
            assertEquals(refused, err().strip());
            assertEquals("", out(), "no key printed");
            assertEquals(1, run("server", "keys", "revoke", "a", "--file", f.toString()));
            assertEquals(refused, err().strip());
            assertEquals(before, Files.readString(f));
            assertEquals(1, run("server", "--keys", f.toString(), "--port", "0"));
            assertEquals("fornax server: the API keys file " + f + " is in a directory writable by group (" + r + "), who could "
                    + "put a file of their own in its place: keep the keys file in a directory only its owner can write, such as "
                    + "~/.config/fornax (0700), or chmod g-w " + r, err().strip());
        } finally {
            Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwx------"));
        }
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw--w----"));
        assertEquals(1, run("server", "--keys", f.toString(), "--port", "0"));
        assertEquals("fornax server: the API keys file " + f + " can be written by group, who could add a key of their own: "
                + "chmod g-w " + f.toRealPath(), err().strip());
    }

    @Test void theOpenServerWarningIsQuietWithAnyKey() {
        assertNotNull(Server.openWarning("0.0.0.0", false, null, null));
        assertNotNull(Server.openWarning("0.0.0.0", false, " ", null));
        assertNull(Server.openWarning("0.0.0.0", false, "sk-chosen", null));
        assertNull(Server.openWarning("0.0.0.0", false, null, "/etc/fornax/keys"));
        assertNull(Server.openWarning("127.0.0.1", true, null, null));
    }

    /** Two {@code add}s at once, in processes of their own: the lock file keeps both lines. */
    @Test void concurrentAddsInSeveralProcessesLoseNoLine() throws Exception {
        Path f = dir.resolve("keys");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<Process> ps = new ArrayList<>();
        int n = 6;
        for (int i = 0; i < n; i++)
            ps.add(new ProcessBuilder(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
                    "org.fornax4j.cli.Main", "server", "keys", "add", "k" + i, "--file", f.toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start());
        List<String> keys = new ArrayList<>();
        for (Process p : ps) {
            assertTrue(p.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, p.exitValue());
            keys.add(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip());
        }
        assertEquals(n, ApiKeys.list(f).size(), Files.readString(f));
        String text = Files.readString(f);
        for (String k : keys) assertTrue(text.contains(hex(k)), k);
    }

    /**
     * {@code fornax key}, the design's name (#940): create (or add) with a priority, list showing it, set changing it
     * or taking it away, and revoke; {@code --name} names a key as the design spells it.
     */
    @Test void fornaxKeyCreatesWithAPrioritySetsAndListsIt() throws Exception {
        String f = dir.resolve("keys").toString();
        String today = LocalDate.now().toString();
        assertEquals(0, run("key", "create", "mail-indexer", "--priority", "batch", "--file", f));
        String indexer = out().strip();
        assertTrue(indexer.matches("fxk_[A-Za-z0-9_-]{43}"), indexer);
        assertEquals("Shown once: store it now." + System.lineSeparator(), err());
        assertEquals(0, run("key", "create", "--name", "script", "--file", f));
        String script = out().strip();
        assertEquals(0, run("server", "keys", "add", "voice", "--priority=live", "--file", f));
        assertEquals(0, run("key", "list", "--file", f));
        assertEquals(List.of("mail-indexer  created " + today + "  priority batch", "script        created " + today,
                "voice         created " + today + "  priority live"), out().lines().toList());

        assertEquals(0, run("key", "set", "script", "--priority", "interactive", "--file", f));
        assertEquals("script's requests run at interactive when they ask for none (a server using " + f
                + " takes it within a second)", out().strip());
        assertEquals(0, run("server", "keys", "set", "mail-indexer", "--priority", "none", "--file", f));
        assertTrue(out().startsWith("mail-indexer's requests run at their calls' own classes when they ask for none"), out());
        assertEquals(0, run("key", "list", "--file", f));
        assertEquals(List.of("mail-indexer  created " + today, "script        created " + today + "  priority interactive",
                "voice         created " + today + "  priority live"), out().lines().toList());
        assertEquals(0, run("key", "revoke", "voice", "--file", f));
        assertTrue(out().startsWith("revoked voice"), out());
        assertEquals(List.of("mail-indexer", "script"), ApiKeys.list(Path.of(f)).stream().map(ApiKeys.Entry::name).toList());
        assertEquals(org.fornax4j.api.Priority.INTERACTIVE, ApiKeys.list(Path.of(f)).get(1).priority());

        assertEquals(1, printed.stream().filter(p -> p.contains(indexer)).count());
        assertEquals(1, printed.stream().filter(p -> p.contains(script)).count());
        for (String p : printed) assertFalse(p.contains(hex(indexer)) || p.contains(hex(script)) || p.contains("sha256"), p);
    }

    @Test void fornaxKeysMistakesAndTheirExitCodes() throws Exception {
        String f = dir.resolve("keys").toString();
        assertEquals(2, run("key"));
        assertTrue(err().startsWith("fornax key: create, set, revoke or list?") && err().contains("usage: fornax key create"),
                err());
        assertEquals(2, run("key", "create", "a", "--priority", "urgent-fxk_x", "--file", f));
        assertTrue(err().startsWith("fornax key: --priority is live, interactive or batch\n"), err());
        assertFalse(err().contains("urgent"), "what was given isn't echoed");
        assertEquals(2, run("key", "create", "a", "--priority", "none", "--file", f));
        assertTrue(err().startsWith("fornax key: --priority is live, interactive or batch\n"), "none is set's alone: " + err());
        assertEquals(2, run("key", "create", "a", "--priority", "background", "--file", f));
        assertEquals(2, run("key", "create", "a", "--name", "b", "--file", f));
        assertTrue(err().startsWith("fornax key: give NAME once: as itself, or as --name NAME"), err());
        assertEquals(2, run("key", "create", "--name", "Bad Name", "--file", f));
        assertTrue(err().contains("a key's name is 1 to 64"), err());
        assertFalse(err().contains("Bad Name"));
        assertEquals(2, run("key", "revoke", "--name", "a", "--file", f));
        assertTrue(err().startsWith("fornax key: only create takes --name"), err());
        assertEquals(2, run("key", "revoke", "a", "--priority", "batch", "--file", f));
        assertTrue(err().startsWith("fornax key: only create and set take --priority"), err());
        assertEquals(2, run("key", "list", "--priority", "batch", "--file", f));
        assertEquals(2, run("key", "set", "a", "--file", f));
        assertTrue(err().startsWith("fornax key: set takes --priority live, interactive, batch or none"), err());
        assertEquals(2, run("key", "set", "a", "--priority", "BATCH", "--file", f));
        assertTrue(err().startsWith("fornax key: --priority is live, interactive or batch, or none\n"), err());
        assertEquals(2, run("key", "set", "--priority", "batch", "--file", f));
        assertTrue(err().contains("set takes one NAME"), err());
        assertFalse(java.nio.file.Files.exists(Path.of(f)), "nothing written by a mistake");

        assertEquals(1, run("key", "set", "a", "--priority", "batch", "--file", f));
        assertEquals("fornax key: there is no keys file at " + f + " (fornax key create NAME makes one)", err().strip());
        assertEquals(0, run("key", "create", "a", "--file", f));
        assertEquals(1, run("key", "set", "b", "--priority", "batch", "--file", f));
        assertEquals("fornax key: there is no key of that name in " + f, err().strip());
        assertEquals(0, run("key", "--no-color", "set", "a", "--priority", "batch", "--file", f));
        assertEquals(org.fornax4j.api.Priority.BATCH, ApiKeys.list(Path.of(f)).getFirst().priority());
    }
}
