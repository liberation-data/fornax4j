package org.liberationdata.fornax.server;

import java.io.IOException;
import java.io.Reader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * </pre>
 *
 * Nothing else is taken: an unknown line is refused, rather than a misspelt setting ignored, and so is a line given
 * twice, rather than the first dropped.
 */
final class PluginsFile {
    /** A plugin's name: what {@code ServerPlugin.name()} must be. */
    static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    /** A plugin's lines the server reads; its others are the plugin's own. */
    static final List<String> SERVER_KEYS = List.of("jar", "sha256", "listen");

    /** One plugin as the file lists it. */
    record Entry(String name, Path jar, byte[] sha256, InetSocketAddress listen, Map<String, String> config) {
        Entry {
            sha256 = sha256.clone();
            config = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(config));
        }

        @Override public byte[] sha256() { return sha256.clone(); }
    }

    private PluginsFile() {}

    /**
     * The plugins {@code file} lists, by name.
     *
     * @throws IllegalArgumentException for a file that can't be read, or a line that isn't right, saying which
     */
    static List<Entry> read(Path file) {
        List<String> twice = new ArrayList<>();
        Properties p = new Properties() {   // a line given twice: the first would be dropped unsaid
            @Override public synchronized Object put(Object key, Object value) {
                if (containsKey(key)) twice.add((String) key);
                return super.put(key, value);
            }
        };
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) { p.load(r); }
        catch (IOException | IllegalArgumentException e) {
            throw new IllegalArgumentException("plugins file " + file + " can't be read: " + e.getMessage(), e);
        }
        if (!twice.isEmpty()) throw bad(file, twice.getFirst(), "is given twice");
        Path folder = file.toAbsolutePath().getParent();
        Map<String, Map<String, String>> plugins = new TreeMap<>();
        Path dir = folder;
        for (String key : p.stringPropertyNames()) {
            String value = p.getProperty(key).strip();
            if (key.equals("dir")) {
                if (value.isEmpty()) throw bad(file, key, "needs a folder");
                dir = folder.resolve(value);
                continue;
            }
            int dot = key.indexOf('.', "plugin.".length());
            if (!key.startsWith("plugin.") || dot < 0 || dot == key.length() - 1)
                throw bad(file, key, "isn't a setting here: dir, or plugin.NAME.jar, .sha256, .listen or the plugin's own");
            String name = key.substring("plugin.".length(), dot);
            if (!NAME.matcher(name).matches())
                throw bad(file, key, "names a plugin " + name + ": a name is lower-case letters, digits and hyphens");
            plugins.computeIfAbsent(name, n -> new TreeMap<>()).put(key.substring(dot + 1), value);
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
        return List.copyOf(entries);
    }

    private static byte[] sha256(Path file, String name, String hex) {
        if (hex.length() != 64 || !hex.chars().allMatch(c -> Character.digit(c, 16) >= 0))
            throw bad(file, "plugin." + name + ".sha256", "must be 64 hex digits, as sha256sum prints them");
        return HexFormat.of().parseHex(hex);
    }

    /** {@code host:port} or {@code [v6]:port}; loopback port 0 for none. */
    static InetSocketAddress listen(Path file, String name, String value) {
        if (value == null || value.isEmpty()) return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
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
