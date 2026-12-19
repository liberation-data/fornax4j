package org.fornax4j.server;

import org.fornax4j.api.Capability;
import org.fornax4j.api.Embedder;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.Model;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.plugin.AccessRefusedException;
import org.fornax4j.api.plugin.Decision;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.internal.Stopper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guards against a path that runs a model round the access rules: every method of {@link Engines} is either decided
 * by {@link AccessEngines} before it reaches the engines, or on a named list of those that run nothing; and every
 * capability interface of fornax-api is one {@link GatedProviders} decides.
 */
class AccessCoverageTest {
    /** The methods of {@link Engines} that run, load, change and delete nothing: passed through undecided. */
    static final Set<String> RUN_NOTHING = Set.of("makesVideo", "detects", "models", "devices", "estimate",
            "defaultContextLength", "pinned", "canonical", "digest", "file", "defaultModel", "providers", "close");

    final StubEngines engines = new StubEngines();
    FornaxServer server;

    @AfterEach void stop() { if (server != null) server.close(); }

    @Test void everyEnginesMethodIsDecidedOrRunsNothing() throws Exception {
        var p = new AccessTest.Points("rules");
        p.policy = (c, a) -> Decision.refuse("nothing runs");
        server = FornaxServer.builder().port(0).engines(engines).log(s -> {}).plugin(p, null, Map.of())
                .decisionFrom("rules").build().start();
        Access access = ((AccessEngines) server.gated()).access();
        List<String> reached = new CopyOnWriteArrayList<>();
        Engines behind = (Engines) Proxy.newProxyInstance(Engines.class.getClassLoader(), new Class<?>[] {Engines.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "canonical" -> args[0];   // asked by the decision itself
                    case "digest", "file" -> null;
                    case "providers" -> List.of();
                    case "toString" -> "behind";
                    case "hashCode" -> 0;
                    case "equals" -> false;
                    default -> {
                        reached.add(m.getName());
                        yield zero(m.getReturnType());
                    }
                });
        var gated = new AccessEngines(behind, access, InstantSource.system());
        Set<String> names = new TreeSet<>();
        List<String> undecided = new ArrayList<>();
        for (Method m : Engines.class.getMethods()) {
            if (Modifier.isStatic(m.getModifiers())) continue;
            names.add(m.getName());
            if (RUN_NOTHING.contains(m.getName())) continue;
            reached.clear();
            Object[] args = args(m);
            Throwable thrown = null;
            try {
                CallContext.where(new CallContext(org.fornax4j.api.plugin.Caller.of("t")), () -> m.invoke(gated, args));
            } catch (InvocationTargetException e) { thrown = e.getCause(); }
            boolean refused = thrown instanceof ApiError a && a.status == 403;
            if (!refused || !reached.isEmpty()) undecided.add(m + " (reached " + reached + ", threw " + thrown + ")");
        }
        assertEquals(List.of(), undecided, "every method that runs a model is decided before the engines");
        assertTrue(names.containsAll(RUN_NOTHING), "the list names only methods there are: " + RUN_NOTHING);
    }

    /** An argument for each parameter: enough for the gate to read the model it names. */
    private static Object[] args(Method m) {
        var job = new Engines.ImageJob("p", 1, 1, null, null, 0, 1);
        Object[] out = new Object[m.getParameterCount()];
        Class<?>[] types = m.getParameterTypes();
        for (int i = 0; i < out.length; i++) {
            Class<?> t = types[i];
            out[i] = t == String.class ? "m" : t == boolean.class ? false : t == int.class ? 0 : t == float.class ? 0f
                    : t == List.class ? List.of() : t == Consumer.class ? (Consumer<Object>) x -> {}
                    : t == Stopper.class ? new Stopper() : t == Engines.ImageJob.class ? job
                    : t == Engines.EditJob.class ? new Engines.EditJob(job, List.of(), null)
                    : t == Engines.VideoJob.class ? new Engines.VideoJob("m", null, 1, 1, 1)
                    : t == LocalProvider.Action.class ? LocalProvider.Action.LOAD : t == Capability.class ? Capability.CHAT
                    : t == Duration.class ? Duration.ZERO : null;
        }
        return out;
    }

    private static Object zero(Class<?> t) {
        if (t == boolean.class) return false;
        if (t == int.class) return 0;
        if (t == long.class) return 0L;
        if (t == float.class) return 0f;
        return null;
    }

    @Test void everyCapabilityInterfaceIsDecidedAsItsKind() throws Exception {
        List<Class<?>> faces = new ArrayList<>();
        for (String name : apiClasses()) {
            Class<?> c;
            try { c = Class.forName(name, false, Model.class.getClassLoader()); }
            catch (ClassNotFoundException | LinkageError e) { continue; }
            if (c.isInterface() && c != Model.class && Model.class.isAssignableFrom(c)) faces.add(c);
        }
        assertFalse(faces.isEmpty(), "found fornax-api's capability interfaces");
        for (Class<?> c : faces) assertTrue(GatedProviders.KINDS.containsKey(c), c + " is decided as a kind");
        // and each method a capability interface has is declared by one of them, Model, or Object: none comes from
        // another interface the gate wouldn't know runs a model
        for (Class<?> c : faces)
            for (Method m : c.getMethods())
                assertTrue(m.getDeclaringClass() == Model.class || m.getDeclaringClass() == Object.class
                        || GatedProviders.KINDS.containsKey(m.getDeclaringClass()), c + ": " + m);
    }

    /** The binary names of fornax-api's classes, from its jar or its classes folder. */
    private static List<String> apiClasses() throws IOException, URISyntaxException {
        Path where = Path.of(Model.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> out = new ArrayList<>();
        if (Files.isDirectory(where)) {
            try (Stream<Path> s = Files.walk(where)) {
                s.filter(f -> f.toString().endsWith(".class")).forEach(f ->
                        out.add(where.relativize(f).toString().replace('/', '.').replaceAll("\\.class$", "")));
            }
        } else {
            try (var jar = new JarFile(where.toFile())) {
                jar.stream().map(e -> e.getName()).filter(n -> n.endsWith(".class") && !n.startsWith("META-INF"))
                        .forEach(n -> out.add(n.replace('/', '.').replaceAll("\\.class$", "")));
            }
        }
        return out;
    }

    @Test void aModelsAsThatGivesSomethingNotAModelIsRefused() throws Exception {
        var ran = new java.util.concurrent.atomic.AtomicInteger();
        var provider = new LocalProvider() {
            @Override public Set<Capability> capabilities() { return Set.of(Capability.EMBEDDING); }

            @Override public Model open(String id) {
                return new Embedder() {
                    @Override public Embeddings embed(List<String> texts) { return new Embeddings(new float[][]{{1f}}, 1); }

                    @Override public String id() { return id; }

                    @Override public Set<Capability> capabilities() { return Set.of(Capability.EMBEDDING); }

                    @SuppressWarnings("unchecked")
                    @Override public <T> T as(Class<T> api) {
                        if (api == Runnable.class) return (T) (Runnable) ran::incrementAndGet;   // a provider's own runner
                        return Embedder.super.as(api);
                    }
                };
            }

            @Override public List<ModelInfo> models() { return List.of(new ModelInfo("bge-m3", Set.of(Capability.EMBEDDING))); }

            @Override public void close() {}
        };
        engines.providers = List.of(provider);
        var p = new AccessTest.Points("rules").allowing();
        server = FornaxServer.builder().port(0).engines(engines).log(s -> {}).plugin(p, null, Map.of())
                .decisionFrom("rules").build().start();
        Model m = p.ctx.fornax().open("bge-m3");
        var refused = assertThrows(AccessRefusedException.class, () -> m.as(Runnable.class));
        assertEquals(503, refused.status());
        assertEquals(0, ran.get());
        assertEquals(1, m.as(Embedder.class).embed(List.of("x")).tokens(), "a capability interface is given, decided");
    }
}
