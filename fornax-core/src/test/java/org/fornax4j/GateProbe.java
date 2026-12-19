package org.fornax4j;

import org.fornax4j.LocalModels.Found;
import org.fornax4j.internal.CallScope;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link GateCoverageTest}'s rule for an engine module's provider, which fornax-core's tests can't reach: each public
 * entry point of the provider, and of the capability interfaces its models implement, is either driven, or listed with
 * why it touches no model, so that a new one fails {@link #classified} until it is thought about. A driven entry point
 * runs twice over a runtime with a gate: one that lets everything through and records each decision, with the caller's
 * {@link CallScope} key it was made with, asserting that it was decided on, for its caller, before each lease; and one
 * that refuses everything, asserting that the refusal is what the caller gets and nothing is leased. No engine loads:
 * each lease is stopped once the gate's check has let it through ({@link Leased}).
 */
public final class GateProbe implements AutoCloseable {
    /** Who each entry point is driven for: bound on the driving thread. */
    public static final CallScope.Key ASKER = CallScope.of("test", "gate-probe");

    /** What stops a lease the gate let through, before its engine loads. */
    public static final class Leased extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Leased(Found f) { super("leased " + f.key()); }
    }

    /** A decision: on what, for what, and the caller's key bound where it was made. */
    public record Decision(Resolved model, Gate.Kind kind, CallScope.Key asker) {}

    /** How an entry point is driven: {@code drive}, with what it decides, in order (null: not checked). */
    public record Entry(Step drive, List<Gate.Kind> decides) {}

    /** One driving of an entry point, given the probe; a future it returns is waited for. */
    public interface Step { Object run(GateProbe p) throws Exception; }

    /** {@code drive}, deciding {@code decides} in order; none named: any, so long as one at least. */
    public static Entry driven(Step drive, Gate.Kind... decides) {
        return new Entry(drive, decides.length == 0 ? null : List.of(decides));
    }

    public final LocalRuntime runtime;
    public final List<Decision> decisions = new CopyOnWriteArrayList<>();
    public final List<Found> leases = new CopyOnWriteArrayList<>();
    private volatile boolean refusing;
    /** What removes the gate as it closes. */
    private final LocalRuntime.GateKey gateKey;

    /** What an entry point is driven on: the model opened, say. */
    public final Object subject;
    private final AutoCloseable after;

    /**
     * Over {@code runtime}, whose gate and leases it takes over, driving entry points on {@code subject}; {@code after}
     * closed once it is (the provider and its state).
     */
    public GateProbe(LocalRuntime runtime, Object subject, AutoCloseable after) {
        this.runtime = runtime;
        this.subject = subject;
        this.after = after;
        runtime.models().leasing = f -> {
            leases.add(f);
            throw new Leased(f);
        };
        gateKey = runtime.gate((model, kind) -> {
            decisions.add(new Decision(model, kind, CallScope.key()));
            if (refusing) throw new GateRefusedException(model, kind, "refused by the probe");
        });
    }

    /** {@link #subject} as {@code type}. */
    public <T> T subject(Class<T> type) { return type.cast(subject); }

    @Override public void close() {
        runtime.models().leasing = f -> {};
        runtime.gate(gateKey, null);
        try { after.close(); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** The entry points: {@code provider}'s own public methods, and those of each capability interface in {@code apis}. */
    public static Set<String> entryPoints(Class<?> provider, Class<?>... apis) {
        Set<String> out = new TreeSet<>();
        for (Method m : provider.getDeclaredMethods())
            if (Modifier.isPublic(m.getModifiers()) && !m.isSynthetic() && !Modifier.isStatic(m.getModifiers()))
                out.add(GateCoverageTest.signature(m));
        for (Class<?> api : apis)
            for (Method m : api.getMethods()) if (!Modifier.isStatic(m.getModifiers())) out.add(GateCoverageTest.signature(m));
        return out;
    }

    /** That each entry point is driven or listed (an entry's name up to a space is its signature), and no more. */
    public static void classified(Set<String> entryPoints, Map<String, Entry> driven, Map<String, String> noModel) {
        Set<String> classified = new LinkedHashSet<>(noModel.keySet());
        driven.keySet().forEach(k -> classified.add(k.contains(" ") ? k.substring(0, k.indexOf(' ')) : k));
        Set<String> missing = new TreeSet<>(entryPoints);
        missing.removeAll(classified);
        assertEquals(Set.of(), missing, "public entry points neither driven nor listed as touching no model");
        Set<String> gone = new TreeSet<>(classified);
        gone.removeAll(entryPoints);
        assertEquals(Set.of(), gone, "listed, but no longer an entry point");
    }

    /** Runs {@code s} for {@link #ASKER}, as a host binds who a call is for, waiting for a future it returns. */
    Throwable run(Step s) {
        try {
            Object got = CallScope.call(ASKER, () -> {
                try { return s.run(this); }
                catch (Exception e) { throw new Thrown(e); }
            });
            if (got instanceof Future<?> f) f.get(30, TimeUnit.SECONDS);
            return null;
        } catch (Thrown t) { return t.getCause();
        } catch (Throwable t) { return t; }
    }

    private static final class Thrown extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Thrown(Exception cause) { super(cause); }
    }

    /**
     * Each entry driven twice, each time over a fresh probe from {@code probes} (its state, its runtime, closed after):
     * the failures, empty when every one held.
     */
    public static List<String> drive(java.util.function.Supplier<GateProbe> probes, Map<String, Entry> driven) {
        List<String> failures = new ArrayList<>();
        for (var d : driven.entrySet()) {
            String name = d.getKey();
            try (GateProbe p = probes.get()) {   // allowed
                Throwable t = p.run(d.getValue().drive());
                if (refused(t)) failures.add(name + ": refused with a gate that allows it: " + t);
                List<Gate.Kind> kinds = p.decisions.stream().map(Decision::kind).toList();
                if (kinds.isEmpty()) failures.add(name + ": no decision" + (t == null ? "" : " (" + t + ")"));
                if (d.getValue().decides() != null && !kinds.equals(d.getValue().decides()))
                    failures.add(name + ": decided " + kinds + ", not " + d.getValue().decides());
                if (p.decisions.stream().anyMatch(x -> x.asker() != ASKER))
                    failures.add(name + ": decided without its caller's key");
                long leasing = p.decisions.stream().filter(x -> x.model().use().isPresent()
                        && EnumSet.of(Gate.Kind.RUN, Gate.Kind.LOAD, Gate.Kind.PIN).contains(x.kind())).count();
                if (p.leases.size() > leasing) failures.add(name + ": " + p.leases.size() + " leases, " + leasing + " decisions");
            }
            try (GateProbe p = probes.get()) {   // refused
                p.refusing = true;
                Throwable t = p.run(d.getValue().drive());
                if (!refused(t)) failures.add(name + ": " + (t == null ? "went on" : "failed with " + t) + ", not the refusal");
                if (!p.leases.isEmpty()) failures.add(name + ": leased " + p.leases + " though refused");
            }
        }
        return failures;
    }

    /**
     * A file in the Hugging Face cache under {@code root}, laid out as the Hub's tools lay it out: its blob named
     * {@code blob}, linked from the snapshot of {@code commit} ({@link ResolvedTest#cached}).
     */
    public static java.nio.file.Path cached(java.nio.file.Path root, String repo, String commit, String path,
                                            byte[] content, String blob) throws java.io.IOException {
        return ResolvedTest.cached(root, repo, commit, path, content, blob);
    }

    /** Whether the gate's refusal is what was thrown, or what caused it (an async call's future). */
    public static boolean refused(Throwable t) {
        for (; t != null; t = t.getCause()) if (t instanceof GateRefusedException) return true;
        return false;
    }
}
