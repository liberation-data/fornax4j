package org.fornax4j.server;

import java.io.IOException;
import java.io.Reader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The plugins file ({@link FornaxServer.Builder#plugins}, {@code fornax server --plugins FILE}): which plugins the
 * server loads, each by name, with its jar's SHA-256 pinned. A {@link Properties} file:
 *
 * <pre>
 * # where the jars are (default: this file's folder); relative to this file's folder
 * dir = plugins
 * # a plugin: its jar (in dir, or a path) and the jar's SHA-256, both required
 * plugin.echo.jar = echo-plugin-1.0.jar
 * plugin.echo.sha256 = 3f5a...   (64 hex digits: sha256sum's)
 * # where its own listener binds (default 127.0.0.1:0); another address than loopback needs an API key
 * plugin.echo.listen = 127.0.0.1:8095
 * # any other plugin.echo.KEY is the plugin's own setting (PluginContext.config())
 * plugin.echo.greeting = hello
 * # the plugin that supplies each of the server's extension points (ServerPlugin.identifier() and the rest), if any
 * caller = echo
 * decision = echo
 * record = echo
 * allowed-models = echo
 * # how long each may take to answer, in milliseconds (default 5000); whether requests wait for their records
 * access-timeout-ms = 2000
 * record-wait = true
 * </pre>
 *
 * Nothing else is taken: an unknown line is refused, rather than a misspelt setting ignored, and so is a line given
 * twice, rather than the first dropped.
 *
 * <p>It says what code runs in the server, so it is held to the keys file's rule ({@link OwnedFile#unsafe}): on POSIX,
 * a file its group or others may write, in a directory they may write, with a directory or link on its path that
 * isn't root's or the server's user's or that they may write, or that isn't itself root's or the server's user's, is
 * refused, as whoever could write it could name a plugin of their own, and pin its jar. So is a {@code dir} set to a
 * folder that breaks the same rule for a directory on the path ({@link OwnedFile#unsafeFolder}): no one else could run
 * a jar from it, as each is pinned, but one put in place of a pinned jar would stop the server starting. A jar named
 * by a path of its own is pinned too, and its folder isn't checked. The jars are loaded from copies hashed as they are
 * made ({@link Plugins}), so a jar changed after the check is refused, never run.
 */
final class PluginsFile {
    /** A plugin's name: what {@code ServerPlugin.name()} must be. */
    static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    /** Where a plugin's listener binds unless told otherwise: loopback, any free port. */
    static final InetSocketAddress DEFAULT_LISTEN = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    /** A plugin's lines the server reads; its others are the plugin's own. */
    static final List<String> SERVER_KEYS = List.of("jar", "sha256", "listen");
    /** The lines naming the plugin that supplies each of the server's extension points ({@link Access}). */
    static final List<String> POINTS = List.of("caller", "decision", "record", "allowed-models");
    /** The most milliseconds {@code access-timeout-ms} takes: a minute. */
    static final long MAX_TIMEOUT_MS = 60_000;

    /**
     * What the file says of the server's extension points ({@link Access}): the plugin named for each, null for
     * none; how long each may take, null for the default; whether requests wait for their records, null for the default.
     */
    record AccessLines(Access.Names names, java.time.Duration timeout, Boolean recordWait) {
        static final AccessLines NONE = new AccessLines(Access.Names.NONE, null, null);
    }

    /** All the file says: its plugins, and its extension points' lines. */
    record Contents(List<Entry> entries, AccessLines access) {}

    /** One plugin as the file lists it. */
    record Entry(String name, Path jar, byte[] sha256, InetSocketAddress listen, Map<String, String> config) {
        Entry {
            sha256 = sha256.clone();
            config = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(config));
        }

        @Override public byte[] sha256() { return sha256.clone(); }
    }

    private PluginsFile() {}

    /** The plugins {@code file} lists, by name, for a server running as this process's user. */
    static List<Entry> read(Path file) { return read(file, ApiKeys.processUid()); }

    /**
     * The plugins {@code file} lists, by name.
     *
     * @param uid the user the server runs as ({@link ApiKeys#processUid}), who may own the file and its path besides
     *            root; a test's may be another
     * @throws IllegalArgumentException for a file that can't be read, isn't safe ({@link OwnedFile#unsafe}), or has a
     *                                  line that isn't right, or a {@code dir} that isn't safe, saying which
     */
    static List<Entry> read(Path file, int uid) { return contents(file, uid).entries(); }

    /** All the file says, for a server running as this process's user. */
    static Contents contents(Path file) { return contents(file, ApiKeys.processUid()); }

    /**
     * All the file says: {@link #read}'s plugins, and the lines for the server's extension points.
     *
     * @throws IllegalArgumentException as {@link #read} throws, and for an extension point's line that isn't right
     */
    static Contents contents(Path file, int uid) {
        List<String> twice = new ArrayList<>();
        Properties p = new Properties() {   // a line given twice: the first would be dropped unsaid
            @Override public synchronized Object put(Object key, Object value) {
                if (containsKey(key)) twice.add((String) key);
                return super.put(key, value);
            }
        };
        try {
            // looked at before the read, as the keys file is: opening a FIFO with no writer would wait for ever
            if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile())
                throw new IllegalArgumentException(ApiKeys.NOT_REGULAR + ": a plugins file is a plain file");
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) { p.load(r); }
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalArgumentException("plugins file " + file + " can't be read: " + e.getMessage(), e);
        }
        // after the read, as the keys file's is: a file put there for the read and taken away before this is refused
        String unsafe = OwnedFile.unsafe(file, uid, OwnedFile.PLUGINS);
        if (unsafe != null) throw new IllegalArgumentException("plugins file " + file + " " + unsafe);
        if (!twice.isEmpty()) throw bad(file, twice.getFirst(), "is given twice");
        Path folder = file.toAbsolutePath().getParent();
        Map<String, Map<String, String>> plugins = new TreeMap<>();
        Path dir = folder;
        boolean dirSet = false;
        Map<String, String> points = new TreeMap<>();
        java.time.Duration timeout = null;
        Boolean recordWait = null;
        for (String key : p.stringPropertyNames()) {
            String value = p.getProperty(key).strip();
            if (POINTS.contains(key)) {
                if (!NAME.matcher(value).matches())
                    throw bad(file, key, "names a plugin by its name: lower-case letters, digits and hyphens");
                points.put(key, value);
                continue;
            }
            if (key.equals("access-timeout-ms")) {
                long ms;
                try { ms = Long.parseLong(value); }
                catch (NumberFormatException e) { ms = -1; }
                if (ms < 1 || ms > MAX_TIMEOUT_MS) throw bad(file, key, "must be a number of milliseconds from 1 to " + MAX_TIMEOUT_MS);
                timeout = java.time.Duration.ofMillis(ms);
                continue;
            }
            if (key.equals("record-wait")) {
                if (!value.equals("true") && !value.equals("false")) throw bad(file, key, "must be true or false");
                recordWait = Boolean.valueOf(value);
                continue;
            }
            if (key.equals("dir")) {
                if (value.isEmpty()) throw bad(file, key, "needs a folder");
                dir = folder.resolve(value);
                dirSet = true;
                continue;
            }
            int dot = key.indexOf('.', "plugin.".length());
            if (!key.startsWith("plugin.") || dot < 0 || dot == key.length() - 1)
                throw bad(file, key, "isn't a setting here: dir, caller, decision, record, allowed-models, "
                        + "access-timeout-ms, record-wait, or plugin.NAME.jar, .sha256, .listen or the plugin's own");
            String name = key.substring("plugin.".length(), dot);
            if (!NAME.matcher(name).matches())
                throw bad(file, key, "names a plugin " + name + ": a name is lower-case letters, digits and hyphens");
            plugins.computeIfAbsent(name, n -> new TreeMap<>()).put(key.substring(dot + 1), value);
        }
        if (dirSet) {   // the file's own folder, the default, was checked with the file
            String why = OwnedFile.unsafeFolder(dir, uid, OwnedFile.JARS);
            if (why != null) throw bad(file, "dir", dir + " " + why);
        }
        List<Entry> entries = new ArrayList<>();
        for (var e : plugins.entrySet()) {
            String name = e.getKey();
            Map<String, String> lines = new TreeMap<>(e.getValue());
            String jar = lines.remove("jar"), sha = lines.remove("sha256"), listen = lines.remove("listen");
            if (jar == null || jar.isEmpty()) throw bad(file, "plugin." + name + ".jar", "is missing: each plugin names its jar");
            if (sha == null || sha.isEmpty())
                throw bad(file, "plugin." + name + ".sha256", "is missing: each plugin's jar is pinned by its SHA-256");
            entries.add(new Entry(name, dir.resolve(jar), sha256(file, name, sha), listen(file, name, listen), lines));
        }
        var names = new Access.Names(points.get("caller"), points.get("decision"), points.get("record"),
                points.get("allowed-models"));
        return new Contents(List.copyOf(entries), new AccessLines(names, timeout, recordWait));
    }

    private static byte[] sha256(Path file, String name, String hex) {
        if (hex.length() != 64 || !hex.chars().allMatch(c -> Character.digit(c, 16) >= 0))
            throw bad(file, "plugin." + name + ".sha256", "must be 64 hex digits, as sha256sum prints them");
        return HexFormat.of().parseHex(hex);
    }

    /** {@code host:port} or {@code [v6]:port}; loopback port 0 for none. */
    static InetSocketAddress listen(Path file, String name, String value) {
        if (value == null || value.isEmpty()) return DEFAULT_LISTEN;
        String key = "plugin." + name + ".listen";
        int colon = value.lastIndexOf(':');
        if (colon <= 0) throw bad(file, key, "must be HOST:PORT (127.0.0.1:8095, [::1]:8095)");
        String host = value.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        int port;
        try { port = Integer.parseInt(value.substring(colon + 1)); }
        catch (NumberFormatException ex) { port = -1; }
        if (port < 0 || port > 65535) throw bad(file, key, "must end in a port from 0 to 65535");
        try { return new InetSocketAddress(InetAddress.getByName(host), port); }
        catch (UnknownHostException ex) { throw bad(file, key, "names no address: " + host); }
    }

    private static IllegalArgumentException bad(Path file, String key, String why) {
        return new IllegalArgumentException("plugins file " + file + ": " + key + " " + why);
    }
}
