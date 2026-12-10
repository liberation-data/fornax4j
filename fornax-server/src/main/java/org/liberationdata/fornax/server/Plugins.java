package org.liberationdata.fornax.server;

import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.internal.Hosting;
import org.liberationdata.fornax.api.plugin.ServerPlugin;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The server's plugins ({@link ServerPlugin}): loaded from the jars its plugins file names ({@link PluginsFile}), each
 * checked against its pinned SHA-256, started after the models it starts with and stopped before they are unloaded.
 *
 * <p>A plugin is trusted code once it loads, as the JDK has had no sandbox since the SecurityManager went, so the
 * protection is in what loads: nothing without a plugins file; only the jars it names; each jar copied to a folder of
 * the server's own as it is hashed, and loaded from that copy, so the bytes checked are the bytes run; a jar that packs
 * fornax-api in, or whose manifest's {@code Class-Path} would load jars no pin covers, refused; and each in a class
 * loader of its own that sees the JDK and fornax-api alone ({@link ApiOnly}), not the server's classes, nor another
 * plugin's. Each refusal names the plugin and its jar.
 *
 * <p>Each plugin's {@link Phase}, changed under the lock alone, through {@link Loaded#move}, which refuses any other
 * step:
 * <ul>
 *   <li>LOADED → STARTING: {@link #start} comes to it, the server not closing</li>
 *   <li>STARTING → STARTED: its start returns before {@link #stop} begins</li>
 *   <li>STARTING → STOPPING: its start returns after {@link #stop} took it, which then calls its stop</li>
 *   <li>STARTING → FAILED: its start throws (its {@code Fornax} ended; its stop never called)</li>
 *   <li>STARTING → LATE: still starting at {@link #stop}'s deadline: its start is interrupted, and left</li>
 *   <li>STARTED → STOPPING: {@link #stop} takes it</li>
 *   <li>STOPPING → STOPPED: its stop returns or throws</li>
 *   <li>STOPPING → LATE: still stopping at {@link #stop}'s deadline: interrupted, and left</li>
 * </ul>
 * The plugins' {@link State}, changed under the lock too:
 * <ul>
 *   <li>NEW → STARTING: the first {@link #start}</li>
 *   <li>STARTING → RUNNING: that start ends, each plugin started or one failed</li>
 *   <li>NEW, STARTING or RUNNING → CLOSING: the first {@link #stop}; no plugin starts after it</li>
 *   <li>any → CLOSED: {@link #close}</li>
 * </ul>
 */
final class Plugins implements AutoCloseable {
    /** How long stopping waits for the plugins' {@link ServerPlugin#stop}, at most. */
    static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);
    /** fornax-api's packages, all under this one: the classes a plugin's loader gives it from the server. */
    static final String API_PACKAGE = "org.liberationdata.fornax.api.";
    private static final String API_PATH = API_PACKAGE.replace('.', '/');
    private static final Pattern VERSIONED = Pattern.compile("META-INF/versions/\\d+/");

    /** What the plugins are given of the server: its providers, its {@code --cors} origins and its keys (null for none). */
    record Host(List<LocalProvider> providers, Set<String> origins, Supplier<KeySet> keys, Consumer<String> log) {}

    /** Where a plugin is in its life: the steps between them are in the class's Javadoc. */
    enum Phase {
        LOADED, STARTING, STARTED, FAILED, STOPPING, STOPPED, LATE;

        /** Whether the class's table allows the step from this phase to {@code to}. */
        boolean leadsTo(Phase to) {
            return switch (this) {
                case LOADED -> to == STARTING;
                case STARTING -> to == STARTED || to == STOPPING || to == FAILED || to == LATE;
                case STARTED -> to == STOPPING;
                case STOPPING -> to == STOPPED || to == LATE;
                case FAILED, STOPPED, LATE -> false;
            };
        }
    }

    /** Where the plugins are as a whole: the steps between them are in the class's Javadoc. */
    enum State { NEW, STARTING, RUNNING, CLOSING, CLOSED }

    /** One plugin loaded. */
    static final class Loaded {
        final PluginsFile.Entry entry;
        final ServerPlugin plugin;
        final URLClassLoader loader;
        /** Its version, read once, as {@code /health} shows it. */
        final String version;
        /** Made as it starts; null before. */
        volatile Fornax fornax;
        /** Where it is: written under the lock, through {@link #move}; read anywhere. */
        private volatile Phase phase = Phase.LOADED;
        /** Counted down as its start returns or throws: what stopping one still starting waits for. */
        final CountDownLatch startEnded = new CountDownLatch(1);
        /** The thread running its start while STARTING, for stopping to interrupt at its deadline: under the lock. */
        private Thread starting;

        private Loaded(PluginsFile.Entry entry, ServerPlugin plugin, URLClassLoader loader, String version) {
            this.entry = entry;
            this.plugin = plugin;
            this.loader = loader;
            this.version = version;
        }

        String name() { return entry.name(); }

        Phase phase() { return phase; }

        /**
         * Steps from {@code from} to {@code to}, under {@link Plugins}' lock.
         *
         * @throws IllegalStateException naming both phases, for one it isn't in or a step the table doesn't allow
         */
        void move(Phase from, Phase to) {
            if (phase != from || !from.leadsTo(to))
                throw new IllegalStateException("plugin " + name() + " can't go from " + from + " to " + to
                        + (phase == from ? "" : ": it is " + phase));
            phase = to;
        }

        /** Where it serves, as it says, or null: what it throws is taken for none. */
        URI url() {
            try { return plugin.url(); }
            catch (RuntimeException e) { return null; }
        }
    }

    private final List<Loaded> loaded;
    /** The jars' copies, in a folder of the server's own; null for none. */
    private final Path copies;
    private final Consumer<String> log;
    /** Guards {@link #state} and each plugin's phase and {@code starting}: a start and a stop on different threads. */
    private final Object lock = new Object();
    private State state = State.NEW;

    private Plugins(List<Loaded> loaded, Path copies, Consumer<String> log) {
        this.loaded = List.copyOf(loaded);
        this.copies = copies;
        this.log = log;
    }

    /** No plugins: the server's without a plugins file. */
    static Plugins none() { return new Plugins(List.of(), null, s -> {}); }

    /**
     * Loads every plugin {@code entries} list, starting none.
     *
     * @param keyed whether the server has API keys, without which a plugin may listen on loopback alone
     * @throws IllegalArgumentException naming the plugin and its jar, for a plugin set to listen past loopback on a
     *                                  server without keys, a jar that isn't there, isn't the one pinned, packs
     *                                  fornax-api, has a {@code Class-Path}, or holds no plugin, more than one, or one
     *                                  by another name; nothing stays loaded then
     */
    static Plugins load(List<PluginsFile.Entry> entries, boolean keyed, Consumer<String> log) {
        if (entries.isEmpty()) return none();
        for (PluginsFile.Entry e : entries)
            if (!keyed && !e.listen().getAddress().isLoopbackAddress())
                throw new IllegalArgumentException("plugin " + e.name() + " is set to listen on "
                        + e.listen().getAddress().getHostAddress() + ", which other machines can reach: give the server an "
                        + "API key (--api-key or --keys), which its listener then requires, or let it listen on loopback");
        Path copies;
        try { copies = Files.createTempDirectory("fornax-plugins-"); }   // the owner's alone, on POSIX
        catch (IOException e) { throw new UncheckedIOException("can't make a folder for the plugins' jars", e); }
        List<Loaded> made = new ArrayList<>();
        try {
            for (PluginsFile.Entry e : entries) made.add(load(e, copies));
        } catch (RuntimeException | Error e) {
            new Plugins(made, copies, log).close();
            throw e;
        }
        log.accept("plugins: " + made.size() + " (" + String.join(", ", made.stream().map(Loaded::name).toList()) + ")");
        return new Plugins(made, copies, log);
    }

    private static Loaded load(PluginsFile.Entry e, Path copies) {
        String jar = e.jar().toString(), named = "plugin " + e.name() + " (" + jar + ")";
        Path copy = copies.resolve(e.name() + ".jar");
        byte[] digest = copy(e.jar(), copy, named);
        if (!MessageDigest.isEqual(digest, e.sha256()))
            throw new IllegalArgumentException(named + ": its SHA-256 is " + HexFormat.of().formatHex(digest)
                    + ", not the one pinned (" + HexFormat.of().formatHex(e.sha256()) + "): refusing to load it");
        check(copy, named);
        URLClassLoader loader;
        try { loader = new URLClassLoader("fornax-plugin-" + e.name(), new URL[]{copy.toUri().toURL()}, ApiOnly.INSTANCE); }
        catch (java.net.MalformedURLException ex) { throw new IllegalStateException(ex); }
        try {
            List<ServerPlugin> found = new ArrayList<>();
            ClassLoader before = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(loader);
            try {
                for (ServerPlugin p : ServiceLoader.load(ServerPlugin.class, loader)) found.add(p);
            } catch (ServiceConfigurationError | RuntimeException | LinkageError ex) {
                throw new IllegalArgumentException(named + " can't be loaded: " + HostedPlugin.Log.oneLine(ex.toString()), ex);
            } finally {
                Thread.currentThread().setContextClassLoader(before);
            }
            if (found.size() != 1)
                throw new IllegalArgumentException(named + " holds " + found.size() + " plugins: a plugin's jar holds one, "
                        + "named in META-INF/services/" + ServerPlugin.class.getName());
            ServerPlugin p = found.getFirst();
            String name, version;
            try {
                name = p.name();
                version = p.version();
            } catch (RuntimeException | LinkageError ex) {
                throw new IllegalArgumentException(named + " can't be loaded: " + HostedPlugin.Log.oneLine(ex.toString()), ex);
            }
            if (!e.name().equals(name))
                throw new IllegalArgumentException(named + " holds a plugin named "
                        + HostedPlugin.Log.oneLine(String.valueOf(name)) + ": the plugins file lists it by its own name");
            return new Loaded(e, p, loader, version);
        } catch (RuntimeException | Error ex) {
            try { loader.close(); } catch (IOException ignored) { }
            throw ex;
        }
    }

    /** Copies the jar to {@code copy}, hashing what is copied: the bytes loaded are the bytes checked. */
    private static byte[] copy(Path jar, Path copy, String named) {
        try {
            // a FIFO would hold the read for ever
            if (!Files.readAttributes(jar, BasicFileAttributes.class).isRegularFile())
                throw new IllegalArgumentException(named + " isn't a file");
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(Files.newInputStream(jar), sha);
                 OutputStream out = Files.newOutputStream(copy)) {
                in.transferTo(out);
            }
            return sha.digest();
        } catch (java.nio.file.NoSuchFileException ex) {
            throw new IllegalArgumentException(named + " isn't there");
        } catch (IOException ex) {
            throw new IllegalArgumentException(named + " can't be read: " + ex.getMessage(), ex);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** Refuses a jar that packs fornax-api, or whose manifest names more jars to load. */
    private static void check(Path copy, String named) {
        try (JarFile jar = new JarFile(copy.toFile())) {
            Manifest m = jar.getManifest();
            if (m != null && m.getMainAttributes().getValue("Class-Path") != null)
                throw new IllegalArgumentException(named + "'s manifest has a Class-Path, which would load jars no pin "
                        + "covers: pack what the plugin needs into its one jar");
            for (JarEntry entry : (Iterable<JarEntry>) jar.stream()::iterator) {
                String name = VERSIONED.matcher(entry.getName()).lookingAt()
                        ? entry.getName().substring(entry.getName().indexOf('/', "META-INF/versions/".length()) + 1)
                        : entry.getName();
                if (name.startsWith(API_PATH))
                    throw new IllegalArgumentException(named + " packs fornax-api (" + entry.getName() + "), which the "
                            + "server gives it: build it against fornax-api without packing it in (Gradle's compileOnly, "
                            + "Maven's provided scope)");
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException(named + " isn't a jar: " + ex.getMessage(), ex);
        }
    }

    /** The plugins, by name, as {@code /health} lists them: {@code {name, version, url}}, url null for none. */
    List<Map<String, Object>> list() {
        return loaded.stream().map(l -> {
            URI url = l.phase == Phase.STARTED ? l.url() : null;   // asked once: the next answer may differ
            return Json.obj("name", l.name(), "version", l.version, "url", url == null ? null : url.toString());
        }).toList();
    }

    /**
     * Starts each plugin in turn, with what it is given of the server; once, as a second call returns doing nothing.
     *
     * @throws IllegalStateException naming the plugin, for one whose start throws, or once {@link #stop} has begun
     *                               (none starts after it; one starting as it begins is waited for and stopped
     *                               there): those started before it are left for {@link #stop}, which the server's
     *                               close calls
     */
    void start(Host host) {
        synchronized (lock) {
            switch (state) {
                case NEW -> state = State.STARTING;
                case STARTING, RUNNING -> { return; }
                case CLOSING, CLOSED -> {
                    for (Loaded l : loaded) if (l.phase == Phase.LOADED) throw closedBefore(l);
                    return;
                }
            }
        }
        try {
            for (Loaded l : loaded) start(l, host);
        } finally {
            synchronized (lock) { if (state == State.STARTING) state = State.RUNNING; }
        }
    }

    private void start(Loaded l, Host host) {
        synchronized (lock) {
            if (state != State.STARTING) throw closedBefore(l);
            l.fornax = Hosting.over(host.providers());
            l.starting = Thread.currentThread();
            l.move(Phase.LOADED, Phase.STARTING);
        }
        HostedPlugin context = new HostedPlugin(l, host);
        ClassLoader before = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(l.loader);
        boolean ok = false, closed;
        try {
            l.plugin.start(context);
            ok = true;
        } catch (Exception | LinkageError | AssertionError e) {   // the server's close stops those started
            throw new IllegalStateException("plugin " + l.name() + " failed to start: " + HostedPlugin.Log.oneLine(e.toString()), e);
        } finally {
            Thread.currentThread().setContextClassLoader(before);
            if (!ok) Hosting.end(l.fornax);
            synchronized (lock) {
                l.starting = null;
                closed = state == State.CLOSING || state == State.CLOSED;
                if (l.phase == Phase.LATE) Thread.interrupted();   // stopping's interrupt, not the caller's
                else l.move(Phase.STARTING, !ok ? Phase.FAILED : closed ? Phase.STOPPING : Phase.STARTED);
            }
            l.startEnded.countDown();
        }
        if (closed) throw new IllegalStateException("the server closed as plugin " + l.name() + " started");
        URI url = l.url();
        log.accept("plugin " + l.name() + (l.version == null ? "" : " " + HostedPlugin.Log.oneLine(l.version))
                + " started" + (url == null ? "" : " at " + url));
    }

    private static IllegalStateException closedBefore(Loaded l) {
        return new IllegalStateException("the server closed before plugin " + l.name() + " started");
    }

    /**
     * Stops each plugin started and not stopped, all at once, each on a thread of its own, waiting {@code timeout} at
     * most for them all: one still stopping then is interrupted, named in the log, and left. One still starting is
     * waited for in the same time, and stopped if its start returns; past the time its start is interrupted. No plugin
     * starts after this begins. Then each one's {@code Fornax} is ended, so that what it left running can't open, list
     * or load a model through it as the pool closes; a model it opened before is cut off as the engines close.
     *
     * @return the names of those not stopped in time
     */
    List<String> stop(Duration timeout) {
        List<Loaded> running = new ArrayList<>();
        Set<Loaded> starting = new HashSet<>();   // those whose start is waited for
        synchronized (lock) {
            if (state == State.CLOSING || state == State.CLOSED) return List.of();
            state = State.CLOSING;
            for (Loaded l : loaded.reversed()) {
                if (l.phase == Phase.STARTED) l.move(Phase.STARTED, Phase.STOPPING);
                else if (l.phase == Phase.STARTING) starting.add(l);
                else continue;
                running.add(l);
            }
        }
        List<Thread> threads = new ArrayList<>();
        for (Loaded l : running) {
            boolean waits = starting.contains(l);
            Thread t = new Thread(() -> {
                Thread.currentThread().setContextClassLoader(l.loader);
                try {
                    // one still starting: then stopped, if its start moved it to STOPPING; one started isn't waited
                    // for, so an interrupt as the deadline passes (at once, for a close with no time) still finds its
                    // stop called
                    if (waits) {
                        if (l.startEnded.getCount() > 0) l.startEnded.await();
                        if (l.phase != Phase.STOPPING) return;
                    }
                    l.plugin.stop();
                }
                catch (InterruptedException e) { log.accept("plugin " + l.name() + " was interrupted stopping"); }
                catch (Exception | LinkageError | AssertionError e) {
                    log.accept("plugin " + l.name() + " failed to stop: " + HostedPlugin.Log.oneLine(e.toString()));
                }
                finally {
                    synchronized (lock) { if (l.phase == Phase.STOPPING) l.move(Phase.STOPPING, Phase.STOPPED); }
                }
            }, "fornax-plugin-stop-" + l.name());
            t.setDaemon(true);   // one that never stops doesn't keep the JVM from exiting
            t.start();
            threads.add(t);
        }
        long deadline = System.nanoTime() + Math.max(0, timeout.toNanos());
        List<String> late = new ArrayList<>();
        for (int i = 0; i < running.size(); i++) {
            Thread t = threads.get(i);
            Loaded l = running.get(i);
            try {
                long left = deadline - System.nanoTime();
                if (left > 0) t.join(Duration.ofNanos(left));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!t.isAlive()) continue;
            synchronized (lock) {
                if (l.phase == Phase.STARTING) {
                    l.starting.interrupt();
                    l.move(Phase.STARTING, Phase.LATE);
                } else if (l.phase == Phase.STOPPING) {
                    l.move(Phase.STOPPING, Phase.LATE);
                } else {
                    continue;   // its start failed or its stop returned just now: its thread is ending
                }
            }
            t.interrupt();
            late.add(l.name());
            log.accept("plugin " + l.name() + " didn't stop within " + timeout.toMillis() + " ms: going on without it");
        }
        for (Loaded l : running) Hosting.end(l.fornax);
        return late;
    }

    /** Closes the class loaders and deletes the jars' copies. Stop the plugins first. */
    @Override public void close() {
        synchronized (lock) { state = State.CLOSED; }
        for (Loaded l : loaded) {
            try { l.loader.close(); } catch (IOException ignored) { }
        }
        if (copies == null) return;
        try (Stream<Path> files = Files.walk(copies)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException ignored) {   // a temporary folder: the system's to clear
        }
    }

    /** The plugins loaded, for tests. */
    List<Loaded> loaded() { return loaded; }

    /** Where they are, for tests. */
    State state() {
        synchronized (lock) { return state; }
    }

    /**
     * The parent of each plugin's class loader: the JDK's classes (the platform loader's, and so the boot loader's),
     * and fornax-api's from the server, the same classes the server has, so the plugin's {@code ServerPlugin} and
     * {@code Fornax} are the server's. Nothing else of the server's: a class of fornax-core, an engine or the server
     * isn't found, nor a fornax-api class from anywhere but fornax-api's own jar. No resources but the JDK's, so a
     * plugin's {@link ServiceLoader} finds its own jar's services alone.
     */
    static final class ApiOnly extends ClassLoader {
        static final ApiOnly INSTANCE = new ApiOnly();
        private final ClassLoader api = ServerPlugin.class.getClassLoader();
        private final URL apiLocation = location(ServerPlugin.class);

        static {
            registerAsParallelCapable();
        }

        private ApiOnly() { super("fornax-api-only", ClassLoader.getPlatformClassLoader()); }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith(API_PACKAGE)) return super.loadClass(name, resolve);
            Class<?> c = api.loadClass(name);
            if (!Objects.equals(location(c), apiLocation)) throw new ClassNotFoundException(name);
            return c;
        }

        private static URL location(Class<?> c) {
            var source = c.getProtectionDomain().getCodeSource();
            return source == null ? null : source.getLocation();
        }
    }
}
