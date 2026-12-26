package org.fornax4j.testmemory;

import org.fornax4j.HfCache;
import org.fornax4j.testmemory.Catalogue.Need;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.commons.annotation.Testable;
import org.junit.platform.commons.support.AnnotationSupport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Runs only the integration tests ({@code *IT}) whose models fit a GPU of {@code -Dfornax.gpuMemory} GB, by what the
 * catalogue says they need ({@link Catalogue}), and skips the rest, saying why. Gradle's
 * {@code -Pfornax.gpuMemory=16} sets it up: it puts this on the tests' class path, where JUnit finds it
 * ({@code junit.jupiter.extensions.autodetection.enabled}), and sets the properties below.
 *
 * <p>A test runs when what it needs is at most {@link #SHARE} of the GPU's memory: the rest is the driver's, the
 * display's, and what a peak measured on another machine leaves out. Where what it needs can't be told (no catalogue
 * model or model file is referenced, or only files of unknown size), it runs, and skips itself as before when its
 * model isn't downloaded. Other tests ({@code *Test}) always run: they load no model.
 *
 * <p>Each decision is a line of {@code -Dfornax.gpuMemory.report} (tab-separated: run, skip or unknown, the test, what
 * it needs in GB, and why), and each file a test that runs would load a {@code fetch} line (repo, file and revision, or
 * {@code -}), for {@code scripts/gpu16-run.sh}. With {@code -Dfornax.gpuMemory.plan=true} every test is skipped
 * after its decision is written: a list of what would run, without a GPU, natives or models.
 */
public final class GpuMemoryCondition implements ExecutionCondition {
    /** The share of the GPU's memory a test may need. */
    public static final double SHARE = 0.8;

    private static Settings settings;

    /** The switches, as Gradle sets them. */
    record Settings(double gpuGb, Catalogue catalogue, Path report, boolean plan) {
        long budget() { return Math.round(gpuGb * SHARE * (1L << 30)); }

        static Settings fromProperties() throws IOException {
            String gb = System.getProperty("fornax.gpuMemory");
            if (gb == null) return null;
            Path catalog = Path.of(System.getProperty("fornax.gpuMemory.catalog", "website/src/data/catalog.json"));
            String report = System.getProperty("fornax.gpuMemory.report");
            return new Settings(Double.parseDouble(gb), Catalogue.read(catalog, GpuMemoryCondition::cachedSize),
                    report == null ? null : Path.of(report), Boolean.getBoolean("fornax.gpuMemory.plan"));
        }
    }

    /** One test's decision. */
    record Decision(String verdict, String test, Need need) {
        boolean runs() { return !verdict.equals("skip"); }
    }

    private static synchronized Settings settings() {
        if (settings == null) {
            try { settings = Settings.fromProperties(); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }
        return settings;
    }

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        Settings s = settings();
        Class<?> testClass = context.getTestClass().orElse(null);
        if (s == null || testClass == null || !isIntegrationTest(testClass)) return ConditionEvaluationResult.enabled("not an integration test");
        var refs = new References(testClass.getClassLoader());
        if (s.plan()) {   // the class's container comes first, and once it is disabled JUnit asks nothing more of it
            if (context.getTestMethod().isEmpty()) for (Decision d : plan(s, refs, testClass)) record(s, d);
            return ConditionEvaluationResult.disabled("gpu memory plan");
        }
        Decision d = context.getTestMethod()
                .map(m -> decide(s, name(testClass, m), refs.ofMethod(testClass, m)))
                .orElseGet(() -> decide(s, name(testClass, null), refs.ofClass(testClass)));
        if (context.getTestMethod().isPresent() || !d.runs()) record(s, d);
        return d.runs() ? ConditionEvaluationResult.enabled(reason(s, d)) : ConditionEvaluationResult.disabled(reason(s, d));
    }

    /** Every test method of a class and of the classes nested in it, decided. */
    static List<Decision> plan(Settings s, References refs, Class<?> testClass) {
        List<Decision> out = new ArrayList<>();
        Decision setup = decide(s, name(testClass, null), refs.ofClass(testClass));
        if (!setup.runs()) return List.of(setup);
        for (Method m : testMethods(testClass)) out.add(decide(s, name(testClass, m), refs.ofMethod(testClass, m)));
        for (Class<?> n : testClass.getDeclaredClasses()) {
            if (n.isAnnotationPresent(Nested.class) && !Modifier.isAbstract(n.getModifiers())) out.addAll(plan(s, refs, n));
        }
        return out;
    }

    static Decision decide(Settings s, String test, References.Found found) {
        Need need = s.catalogue().need(found.strings(), found.files());
        String verdict = !need.known() ? "unknown" : need.bytes() > s.budget() ? "skip" : "run";
        return new Decision(verdict, test, need);
    }

    static String reason(Settings s, Decision d) {
        String budget = Catalogue.gb(s.budget()) + " (" + Math.round(SHARE * 100) + "% of " + gb(s.gpuGb()) + " GB)";
        return switch (d.verdict()) {
            case "skip" -> "needs " + (d.need().atLeast() ? "at least " : "") + Catalogue.gb(d.need().bytes()) + ", over the "
                    + budget + ": " + d.need().why();
            case "run" -> "needs " + (d.need().atLeast() ? "at least " : "") + Catalogue.gb(d.need().bytes()) + ", within the "
                    + budget + ": " + d.need().why();
            default -> "needs an unknown amount (" + d.need().why() + "), so it runs";
        };
    }

    static synchronized void record(Settings s, Decision d) {
        if (!d.runs()) System.out.println("gpu-memory: skipped " + d.test() + ": " + reason(s, d));
        if (s.report() == null) return;
        StringBuilder lines = new StringBuilder();
        String need = d.need().known() ? String.format(Locale.ROOT, "%s%.1f", d.need().atLeast() ? ">=" : "",
                d.need().bytes() / (double) (1L << 30)) : "?";
        lines.append(String.join("\t", d.verdict(), d.test(), need, d.need().why())).append('\n');
        if (d.runs()) s.catalogue().downloads(d.need()).forEach((f, revision) ->
                lines.append(String.join("\t", "fetch", f.repo(), f.path(), revision == null ? "-" : revision)).append('\n'));
        try {
            Files.createDirectories(s.report().toAbsolutePath().getParent());
            Files.writeString(s.report(), lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** An integration test: one whose outermost class's name ends in IT, as the build names those that load models. */
    static boolean isIntegrationTest(Class<?> c) {
        while (c.getEnclosingClass() != null) c = c.getEnclosingClass();
        return c.getSimpleName().endsWith("IT");
    }

    /** A class's test methods, its superclasses' included, as JUnit finds them: annotated with a {@code @Testable} annotation. */
    static List<Method> testMethods(Class<?> testClass) {
        List<Method> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Class<?> c = testClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isPrivate(m.getModifiers()) || !seen.add(m.getName() + References.descriptor(m))) continue;
                if (AnnotationSupport.isAnnotated(m, Testable.class)) out.add(m);
            }
        }
        return out;
    }

    static String name(Class<?> testClass, Method m) {
        String c = testClass.getName().substring(testClass.getPackageName().length() + 1);
        return m == null ? c : c + "#" + m.getName();
    }

    private static String gb(double gb) { return gb == Math.rint(gb) ? String.valueOf((long) gb) : String.valueOf(gb); }

    /** A file's size in the Hugging Face cache, if it is there. */
    static OptionalLong cachedSize(String repo, String path) {
        try {
            var p = HfCache.find(repo, path);
            return p.isPresent() ? OptionalLong.of(Files.size(p.get())) : OptionalLong.empty();
        } catch (IOException | IllegalArgumentException e) {
            return OptionalLong.empty();
        }
    }
}
