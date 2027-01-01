package org.fornax4j.server;

import org.fornax4j.api.Fornax;
import org.fornax4j.api.internal.Hosting;
import org.fornax4j.api.plugin.AudioDecoder;
import org.fornax4j.api.plugin.ServerPlugin;
import org.fornax4j.api.spi.LocalProvider;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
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
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.Optional;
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
 * checked against its pinned SHA-256, or given to its builder by the app that embeds it
 * ({@link FornaxServer.Builder#plugin}); started after the models it starts with (but those that supply the server's
 * extension points, started before) and stopped before they are unloaded.
 * Both are a {@link Spec}, which only the step that obtains the instance tells apart ({@link Source}): the rest is one
 * path.
 *
 * <p>A plugin is trusted code once it loads, as the JDK has had no sandbox since the SecurityManager went, so the
 * protection is in what loads: nothing without a plugins file; only the jars it names; each jar copied to a folder of
 * the server's own as it is hashed, and loaded from that copy, so the bytes checked are the bytes run; a jar that packs
 * fornax-api in, or whose manifest's {@code Class-Path} would load jars no pin covers, refused; and each in a class
 * loader of its own that sees the JDK and fornax-api alone ({@link ApiOnly}), not the server's classes, nor another
 * plugin's. Each refusal names the plugin and its jar. A plugin given to the builder has none of this, and needs none:
 * it is the embedding app's own code, already in the JVM, so there is nothing to pin, and it runs in its own class's
 * loader, as the rest of that app does. Its listener is held to the same rule as a jar's.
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
    static final String API_PACKAGE = "org.fornax4j.api.";
    private static final String API_PATH = API_PACKAGE.replace('.', '/');
    private static final Pattern VERSIONED = Pattern.compile("META-INF/versions/\\d+/");
    /** The instances given to builders ({@link Source.Given}) that a server not yet closed holds, by identity. */
    private static final Set<ServerPlugin> GIVEN_IN_USE = Collections.newSetFromMap(new IdentityHashMap<>());

    /**
     * What the plugins are given of the server: its providers, its {@code --cors} origins, its keys (null for none), and
     * its audio decoder (empty where it can't decode), asked for when a plugin asks.
     */
    record Host(List<LocalProvider> providers, Set<String> origins, Supplier<KeySet> keys, Consumer<String> log,
                Supplier<Optional<AudioDecoder>> audio) {
        /** A host that offers no audio decoder. */
        Host(List<LocalProvider> providers, Set<String> origins, Supplier<KeySet> keys, Consumer<String> log) {
            this(providers, origins, keys, log, Optional::empty);
        }
    }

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

    /**
     * A plugin to run: its name, where its own listener binds, its own settings, and where its instance comes from
     * ({@link Source}). The plugins file's entries are made into these, so that everything after an instance is
     * obtained (the listen check, the start order, its context, its stop, and what each failure says) is one path,
     * whatever the source.
     *
     * @param listen null for {@link PluginsFile#DEFAULT_LISTEN}
     * @param config copied, read-only
     */
    record Spec(String name, InetSocketAddress listen, Map<String, String> config, Source source) {
        Spec {
            Objects.requireNonNull(source, "source");
            if (name == null || !PluginsFile.NAME.matcher(name).matches())
                throw new IllegalArgumentException(source.describe() + " is named "
                        + HostedPlugin.Log.oneLine(String.valueOf(name)) + ": a plugin's name is from 1 to 64 lower-case "
                        + "letters, digits and hyphens, starting with a letter or a digit");
            if (listen == null) listen = PluginsFile.DEFAULT_LISTEN;
            else if (listen.isUnresolved())
                throw new IllegalArgumentException("plugin " + name + " is set to listen on " + listen.getHostString()
                        + ", which isn't resolved: give an address");
            config = Collections.unmodifiableMap(new LinkedHashMap<>(config));
            for (var e : config.entrySet())
                if (e.getKey() == null || e.getValue() == null)
                    throw new NullPointerException("plugin " + name + "'s settings hold a null key or value");
        }

        /** A plugin the embedding app gives the builder ({@link FornaxServer.Builder#plugin}), named by its name(). */
        static Spec given(ServerPlugin plugin, InetSocketAddress listen, Map<String, String> config) {
            var source = new Source.Given(Objects.requireNonNull(plugin, "plugin"));
            return new Spec(plugin.name(), listen, Objects.requireNonNull(config, "settings"), source);
        }

        /** The plugins file's {@code entry}. */
        static Spec of(PluginsFile.Entry entry) {
            return new Spec(entry.name(), entry.listen(), entry.config(), new Source.Jar(entry.jar(), entry.sha256()));
        }
    }

    /** Where a plugin's instance comes from: the one step that differs between plugins. */
    sealed interface Source {
        /** It, as a refusal names it: where it comes from. */
        String describe();

        /**
         * A jar the plugins file names, pinned by its SHA-256: copied, checked against the pin, and loaded from the copy
         * in a class loader of its own ({@link ApiOnly}).
         */
        record Jar(Path jar, byte[] sha256) implements Source {
            public Jar { sha256 = sha256.clone(); }

            @Override public byte[] sha256() { return sha256.clone(); }

            @Override public String describe() { return "the plugins file's plugin (" + jar + ")"; }
        }

        /**
         * An instance the embedding app gives the builder: its own code, trusted as the rest of the app is, as it is
         * already in the JVM. No jar, pin or class loader of its own: the instance is the plugin.
         */
        record Given(ServerPlugin plugin) implements Source {
            @Override public String describe() {
                return "a plugin given to the builder (" + plugin.getClass().getName() + ")";
            }
        }
    }

    /** One plugin loaded. */
    static final class Loaded {
        final Spec spec;
        final ServerPlugin plugin;
        /** Its context class loader as it starts and stops: its jar's, or the class's own for one given. */
        final ClassLoader loader;
        /** The loader made for its jar, which closing the plugins closes; null for none. */
        private final URLClassLoader owned;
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

        private Loaded(Spec spec, ServerPlugin plugin, ClassLoader loader, URLClassLoader owned, String version) {
            this.spec = spec;
            this.plugin = plugin;
            this.loader = loader;
            this.owned = owned;
            this.version = version;
        }

        String name() { return spec.name(); }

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
    /** The order they start in ({@link #start(Host, List, Runnable)}), stopping's in reverse; by name before. */
    private volatile List<Loaded> order;
    /** The jars' copies, in a folder of the server's own; null for none. */
    private final Path copies;
    private final Consumer<String> log;
    /** Guards {@link #state} and each plugin's phase and {@code starting}: a start and a stop on different threads. */
    private final Object lock = new Object();
    private State state = State.NEW;

    private Plugins(List<Loaded> loaded, Path copies, Consumer<String> log) {
        this.loaded = List.copyOf(loaded);
        this.order = this.loaded;
        this.copies = copies;
        this.log = log;
    }

    /** No plugins: the server's without a plugins file. */
    static Plugins none() { return new Plugins(List.of(), null, s -> {}); }

    /**
     * Loads every plugin {@code specs} list, starting none; they start in the order of their names.
     *
     * @param keyed whether the server has API keys, without which a plugin may listen on loopback alone
     * @throws IllegalArgumentException naming the plugin (and its jar, for one), for two plugins by one name, a plugin
     *                                  set to listen past loopback on a server without keys, a jar that isn't there,
     *                                  isn't the one pinned, packs fornax-api, has a {@code Class-Path}, or holds no
     *                                  plugin, more than one, or one by another name; nothing stays loaded then
     */
    static Plugins load(List<Spec> specs, boolean keyed, Consumer<String> log) {
        if (specs.isEmpty()) return none();
        Map<String, Spec> byName = new HashMap<>();
        for (Spec s : specs) {
            Spec first = byName.putIfAbsent(s.name(), s);
            if (first != null)
                throw new IllegalArgumentException("two plugins are named " + s.name() + ": " + first.source().describe()
                        + " and " + s.source().describe() + "; each needs a name of its own, by which /health and the log "
                        + "name it");
        }
        List<Spec> sorted = specs.stream().sorted(Comparator.comparing(Spec::name)).toList();
        for (Spec s : sorted)
            if (!keyed && !s.listen().getAddress().isLoopbackAddress())
                throw new IllegalArgumentException("plugin " + s.name() + " is set to listen on "
                        + s.listen().getAddress().getHostAddress() + ", which other machines can reach: give the server an "
                        + "API key (" + (s.source() instanceof Source.Given ? "the builder's apiKey or keysFile" : "--api-key or --keys")
                        + "), which its listener then requires, or let it listen on loopback");
        Path copies = null;
        if (sorted.stream().anyMatch(s -> s.source() instanceof Source.Jar))
            try { copies = Files.createTempDirectory("fornax-plugins-"); }   // the owner's alone, on POSIX
            catch (IOException e) { throw new UncheckedIOException("can't make a folder for the plugins' jars", e); }
        List<Loaded> made = new ArrayList<>();
        try {
            for (Spec s : sorted) made.add(load(s, copies));
        } catch (RuntimeException | Error e) {
            new Plugins(made, copies, log).close();
            throw e;
        }
        log.accept("plugins: " + made.size() + " (" + String.join(", ", made.stream().map(Loaded::name).toList()) + ")");
        return new Plugins(made, copies, log);
    }

    /** {@code s}'s instance, by its source, and its version, read as each plugin's is. */
    private static Loaded load(Spec s, Path copies) {
        return switch (s.source()) {
            case Source.Jar j -> jar(s, j, copies);
            case Source.Given g -> given(s, g.plugin());
        };
    }

    /**
     * {@code s}'s given instance, held as this server's until the plugins close: one instance runs in one server at a
     * time, as its start and stop are called once each for it.
     */
    private static Loaded given(Spec s, ServerPlugin p) {
        String version = version(p, "plugin " + s.name() + " (" + p.getClass().getName() + ")");
        synchronized (GIVEN_IN_USE) {
            if (!GIVEN_IN_USE.add(p))
                throw new IllegalArgumentException("plugin " + s.name() + " (" + p.getClass().getName() + ") is already "
                        + "another server's, until that server closes: give each server an instance of its own");
        }
        return new Loaded(s, p, p.getClass().getClassLoader(), null, version);
    }

    /**
     * {@code s}'s plugin from its jar: copied to {@code copies} as it is hashed, checked against the pin and for what
     * a jar mustn't hold, and loaded from the copy in a class loader of its own, which the plugins' close closes.
     */
    private static Loaded jar(Spec s, Source.Jar j, Path copies) {
        String named = "plugin " + s.name() + " (" + j.jar() + ")";
        Path copy = copies.resolve(s.name() + ".jar");
        byte[] digest = copy(j.jar(), copy, named);
        if (!MessageDigest.isEqual(digest, j.sha256()))
            throw new IllegalArgumentException(named + ": its SHA-256 is " + HexFormat.of().formatHex(digest)
                    + ", not the one pinned (" + HexFormat.of().formatHex(j.sha256()) + "): refusing to load it");
        check(copy, named);
        URLClassLoader loader;
        try { loader = new URLClassLoader("fornax-plugin-" + s.name(), new URL[]{copy.toUri().toURL()}, ApiOnly.INSTANCE); }
        catch (java.net.MalformedURLException ex) { throw new IllegalStateException(ex); }
        try {
            List<ServerPlugin> found = new ArrayList<>();
            ClassLoader before = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(loader);
            try {
                for (ServerPlugin p : ServiceLoader.load(ServerPlugin.class, loader)) found.add(p);
            } catch (ServiceConfigurationError | RuntimeException | LinkageError ex) {
                throw unloadable(named, ex);
            } finally {
                Thread.currentThread().setContextClassLoader(before);
            }
            if (found.size() != 1)
                throw new IllegalArgumentException(named + " holds " + found.size() + " plugins: a plugin's jar holds one, "
                        + "named in META-INF/services/" + ServerPlugin.class.getName());
            ServerPlugin p = found.getFirst();
            String name;
            try { name = p.name(); }
            catch (RuntimeException | LinkageError ex) { throw unloadable(named, ex); }
            if (!s.name().equals(name))
                throw new IllegalArgumentException(named + " holds a plugin named "
                        + HostedPlugin.Log.oneLine(String.valueOf(name)) + ": the plugins file lists it by its own name");
            return new Loaded(s, p, loader, loader, version(p, named));
        } catch (RuntimeException | Error ex) {
            try { loader.close(); } catch (IOException ignored) { }
            throw ex;
        }
    }

    /** Its version, as {@code /health} shows it: asked once, as it loads, and what it throws refuses it. */
    private static String version(ServerPlugin p, String named) {
        try { return p.version(); }
        catch (RuntimeException | LinkageError ex) { throw unloadable(named, ex); }
    }

    private static IllegalArgumentException unloadable(String named, Throwable ex) {
        return new IllegalArgumentException(named + " can't be loaded: " + HostedPlugin.Log.oneLine(ex.toString()), ex);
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

    /**
     * Where the plugin named {@code name} serves, as {@code /health} lists it: its {@link ServerPlugin#url} once
     * started, else null (not started yet, failed, stopping or stopped, no such plugin, or none of its own).
     */
    URI url(String name) {
        for (Loaded l : loaded)
            if (l.name().equals(name)) return l.phase == Phase.STARTED ? l.url() : null;
        return null;
    }

    /** The plugins, by name, as {@code /health} lists them: {@code {name, version, url}}, url null for none. */
    List<Map<String, Object>> list() {
        return loaded.stream().map(l -> {
            URI url = l.phase == Phase.STARTED ? l.url() : null;   // asked once: the next answer may differ
            return Json.obj("name", l.name(), "version", l.version, "url", url == null ? null : url.toString());
        }).toList();
    }

    /**
     * What each plugin's start runs in, given its name: the server binds the plugin's own call there, for its access
     * rules ({@link Access#runAs}); by default, as it is.
     */
    volatile java.util.function.BiConsumer<String, Runnable> around = (name, work) -> work.run();

    /** {@link #start(Host, List, Runnable)} with none first and nothing between: each in the order of their names. */
    void start(Host host) { start(host, List.of(), () -> {}); }

    /**
     * Starts each plugin in turn, with what it is given of the server: those {@code first} names, in its order (the
     * plugins that supply the server's extension points), then runs {@code between} (the server's own start work), then
     * the rest in the order of their names. Once, as a second call returns doing nothing.
     *
     * @throws IllegalStateException naming the plugin, for one whose start throws, or once {@link #stop} has begun
     *                               (none starts after it; one starting as it begins is waited for and stopped
     *                               there): those started before it are left for {@link #stop}, which the server's
     *                               close calls; and whatever {@code between} throws, the rest not started
     */
    void start(Host host, List<String> first, Runnable between) {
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
        List<Loaded> ordered = new ArrayList<>();
        for (String name : first)
            loaded.stream().filter(l -> l.name().equals(name)).findFirst().ifPresent(ordered::add);
        int before = ordered.size();
        for (Loaded l : loaded) if (!ordered.contains(l)) ordered.add(l);
        order = List.copyOf(ordered);
        try {
            for (Loaded l : ordered.subList(0, before)) around.accept(l.name(), () -> start(l, host));
            between.run();
            for (Loaded l : ordered.subList(before, ordered.size())) around.accept(l.name(), () -> start(l, host));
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
            for (Loaded l : order.reversed()) {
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

    /**
     * Closes the class loaders, deletes the jars' copies and lets the given instances go, but those LATE. Stop the
     * plugins first.
     */
    @Override public void close() {
        boolean first;
        synchronized (lock) {
            first = state != State.CLOSED;
            state = State.CLOSED;
        }
        for (Loaded l : loaded) {
            // once: a second close mustn't let go of an instance another server has taken since; nor of one LATE, its
            // start or stop still running on a thread of this server's, so held for good
            if (first && l.spec.source() instanceof Source.Given && l.phase != Phase.LATE)
                synchronized (GIVEN_IN_USE) { GIVEN_IN_USE.remove(l.plugin); }
            if (l.owned == null) continue;
            try { l.owned.close(); } catch (IOException ignored) { }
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
