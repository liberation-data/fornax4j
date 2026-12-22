package org.fornax4j.server;

import org.fornax4j.api.plugin.ServerPlugin;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

/**
 * Plugin jars for the tests, built in a temporary folder from {@link #SOURCE} with javax.tools against fornax-api alone,
 * as a plugin's author builds one. The plugin does as its settings say ({@code PluginContext.config()}), and tells the
 * test what happened in a list it finds in the system properties (a JDK class, which its loader shares with the test).
 */
final class PluginJars {
    private PluginJars() {}

    /**
     * The plugin. Its settings: {@code events}, the system property holding the list it appends to (and where it puts
     * its context, under {@code events.context}); {@code mode}: {@code fail} throws in start and {@code fail-stop} in stop, {@code hang} never
     * returns from stop until interrupted, {@code block} waits in start for the {@code CountDownLatch} at
     * {@code events.gate}, or an interrupt, {@code flicker}
     * gives its URL on every second ask alone; {@code probe}: class names it tries to load, each told as
     * {@code sees NAME} or {@code blind NAME}. It lists the server's models through its Fornax (a gate's refusal of the
     * listing caught by fornax-api's type, told as {@code models refused STATUS CODE}), and serves on its own
     * listener, answering with the guard's verdict. Its version is 1.2.3, or the system property
     * {@code fornax.test.plugin.version.NAME}; one starting {@code !} it throws, with the rest as its message.
     */
    static final String SOURCE = """
            package test.plugin;

            import com.sun.net.httpserver.HttpServer;
            import org.fornax4j.api.ModelInfo;
            import org.fornax4j.api.RefusedException;
            import org.fornax4j.api.plugin.Admission;
            import org.fornax4j.api.plugin.PluginContext;
            import org.fornax4j.api.plugin.ServerPlugin;

            import java.net.URI;
            import java.util.List;

            public class TestPlugin implements ServerPlugin {
                private PluginContext ctx;
                private HttpServer http;
                private List<String> events;

                @Override public String name() { return "NAME"; }

                @Override public String version() {
                    String v = System.getProperty("fornax.test.plugin.version." + name(), "1.2.3");
                    if (v.startsWith("!")) throw new IllegalStateException(v.substring(1));
                    return v;
                }

                @SuppressWarnings("unchecked")
                @Override public void start(PluginContext ctx) throws Exception {
                    this.ctx = ctx;
                    events = (List<String>) System.getProperties().get(ctx.config().get("events"));
                    System.getProperties().put(ctx.config().get("events") + ".context", ctx);
                    events.add("start " + name());
                    for (String c : ctx.config().getOrDefault("probe", "").split(","))
                        if (!c.isEmpty()) {
                            try { Class.forName(c, false, getClass().getClassLoader()); events.add("sees " + c); }
                            catch (ClassNotFoundException e) { events.add("blind " + c); }
                        }
                    if ("fail".equals(ctx.config().get("mode"))) throw new IllegalStateException("no\\nluck");
                    if ("block".equals(ctx.config().get("mode")))
                        try {
                            ((java.util.concurrent.CountDownLatch) System.getProperties().get(ctx.config().get("events") + ".gate")).await();
                        } catch (InterruptedException e) { events.add("start interrupted " + name()); throw e; }
                    try { events.add("models " + ctx.fornax().models().stream().map(ModelInfo::id).toList()); }
                    catch (RefusedException e) { events.add("models refused " + e.status() + " " + e.code()); }
                    catch (RuntimeException e) { events.add("models " + e.getClass().getSimpleName()); }
                    http = HttpServer.create(ctx.listenAddress(), 0);
                    http.createContext("/", ex -> {
                        var h = ex.getRequestHeaders();
                        Admission a = ctx.guard().admit(ex.getRequestMethod(), h.getFirst("Host"), h.getFirst("Origin"),
                                h.getFirst("Authorization"));
                        a.headers().forEach(ex.getResponseHeaders()::set);
                        ex.sendResponseHeaders(a.admitted() ? 204 : a.refusal().status(), -1);
                        ex.close();
                    });
                    http.start();
                }

                private int asked;

                @Override public URI url() {
                    if ("flicker".equals(ctx.config().get("mode")) && ++asked % 2 == 1) return null;
                    return http == null ? null : URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/");
                }

                @Override public void stop() throws Exception {
                    events.add("stop " + name());
                    if (http != null) http.stop(0);
                    if ("fail-stop".equals(ctx.config().get("mode"))) throw new IllegalStateException("stop\\nfailed");
                    if ("hang".equals(ctx.config().get("mode"))) {
                        try { Thread.sleep(60_000); }
                        catch (InterruptedException e) { events.add("interrupted " + name()); throw e; }
                    }
                }
            }
            """;

    /** A jar holding the test plugin named {@code name}, with {@code extra} entries and {@code manifest} lines. */
    static Path jar(Path dir, String name, Map<String, byte[]> extra, Map<String, String> manifest) throws IOException {
        Path src = dir.resolve("src-" + name), classes = dir.resolve("classes-" + name);
        Files.createDirectories(src.resolve("test/plugin"));
        Files.createDirectories(classes);
        Path java = src.resolve("test/plugin/TestPlugin.java");
        Files.writeString(java, SOURCE.replace("\"NAME\"", "\"" + name + "\""));
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int status = javac.run(null, null, errors, "-proc:none", "-classpath", apiClasspath(), "-d", classes.toString(),
                java.toString());
        if (status != 0) throw new IllegalStateException("the test plugin didn't compile:\n" + errors);
        Manifest m = new Manifest();
        m.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.forEach((k, v) -> m.getMainAttributes().putValue(k, v));
        Path jar = dir.resolve(name + ".jar");
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream j = new JarOutputStream(out, m)) {
            try (Stream<Path> files = Files.walk(classes)) {
                for (Path f : files.filter(Files::isRegularFile).toList())
                    put(j, classes.relativize(f).toString().replace('\\', '/'), Files.readAllBytes(f));
            }
            put(j, "META-INF/services/" + ServerPlugin.class.getName(), "test.plugin.TestPlugin\n".getBytes(StandardCharsets.UTF_8));
            for (var e : extra.entrySet()) put(j, e.getKey(), e.getValue());
        }
        return jar;
    }

    static Path jar(Path dir, String name) throws IOException { return jar(dir, name, Map.of(), Map.of()); }

    private static void put(JarOutputStream j, String name, byte[] bytes) throws IOException {
        j.putNextEntry(new JarEntry(name));
        j.write(bytes);
        j.closeEntry();
    }

    /** Where fornax-api's classes are: all a plugin is compiled against. */
    private static String apiClasspath() {
        try { return Path.of(ServerPlugin.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(); }
        catch (URISyntaxException e) { throw new IllegalStateException(e); }
    }

    static String sha256(Path file) throws IOException {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /**
     * A plugins file with these lines, written by its owner alone, as the server requires whatever the test's umask
     * ({@link OwnedFile#unsafe}).
     */
    static Path file(Path dir, List<String> lines) throws IOException {
        Path f = Files.writeString(dir.resolve("plugins.properties"), String.join("\n", lines) + "\n");
        if (ApiKeys.posix()) Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        return f;
    }

    /** The lines that load {@code jar} as plugin {@code name}, pinned to its SHA-256, with these settings of its own. */
    static List<String> entry(String name, Path jar, String events, String... settings) throws IOException {
        var lines = new java.util.ArrayList<>(List.of("plugin." + name + ".jar = " + jar.toString().replace('\\', '/'),
                "plugin." + name + ".sha256 = " + sha256(jar), "plugin." + name + ".events = " + events));
        for (String s : settings) lines.add("plugin." + name + "." + s);
        return lines;
    }
}
