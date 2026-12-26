package org.fornax4j;

import org.fornax4j.ModelNeeds.Need;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Runs only the tests whose declared models ({@link Models}) fit a GPU of {@code -Dfornax.gpuMemory} GB, by what the
 * catalogue says they need ({@link ModelNeeds}), and skips the rest, saying why (#1335). Gradle's
 * {@code -Pfornax.gpuMemory=16} sets it up: it turns on JUnit's extension autodetection, which finds this in
 * {@code META-INF/services}, and sets the properties below. A test that declares no model runs.
 *
 * <p>A test runs when what it needs is at most {@link #SHARE} of the GPU's memory: the rest is the driver's, the
 * display's, and what a peak measured on another machine leaves out. A file outside the catalogue is sized by its copy
 * in the Hugging Face cache, else by {@code -Dfornax.gpuMemory.sizes}, a file of the sizes the Hub gave (tab-separated:
 * repo, file and bytes), so that a plan made before the downloads decides as the run after them will. Where what it
 * needs can't be told (only files of unknown size), it runs, and skips itself as before when they aren't there.
 *
 * <p>Each decision is a line of {@code -Dfornax.gpuMemory.report} (tab-separated: run, skip or unknown, the test, what
 * it needs in GB, and why), and each file a test that runs would load or read ({@link Models#reads}) a {@code fetch}
 * line (repo, file and revision, or {@code -}), and each file it loads of unknown size an {@code unsized} line too, for
 * {@code scripts/gpu-tests.sh}, which asks the Hub their sizes and plans again with them. With
 * {@code -Dfornax.gpuMemory.plan=true} nothing runs: as a test listener, this decides every test of the plan JUnit is
 * about to run, after Gradle's filters and tags, and disables them all, so the list needs no GPU, natives or models.
 */
public final class GpuMemoryCondition implements ExecutionCondition, TestExecutionListener {
    /** The share of the GPU's memory a test may need. */
    public static final double SHARE = 0.8;

    private static Settings settings;
    private static boolean read;
    private static final Set<String> recorded = new HashSet<>();

    /** The switches, as Gradle sets them. */
    record Settings(double gpuGb, ModelNeeds needs, Path report, boolean plan) {
        long budget() { return Math.round(gpuGb * SHARE * (1L << 30)); }

        static Settings fromProperties() throws IOException {
            String gb = System.getProperty("fornax.gpuMemory");
            if (gb == null) return null;
            Path catalog = Path.of(System.getProperty("fornax.gpuMemory.catalog", "website/src/data/catalog.json"));
            String report = System.getProperty("fornax.gpuMemory.report");
            String sizes = System.getProperty("fornax.gpuMemory.sizes", "");
            var hub = sizes.isBlank() ? Map.<ModelNeeds.File, Long>of() : hubSizes(Path.of(sizes));
            return new Settings(Double.parseDouble(gb), ModelNeeds.read(catalog, sizes(GpuMemoryCondition::cachedSize, hub)),
                    report == null ? null : Path.of(report), Boolean.getBoolean("fornax.gpuMemory.plan"));
        }
    }

    /** One test's decision. */
    record Decision(String verdict, String test, Need need) {
        boolean runs() { return !verdict.equals("skip"); }
    }

    private static synchronized Settings settings() {
        if (!read) {
            try { settings = Settings.fromProperties(); }
            catch (IOException e) { throw new UncheckedIOException(e); }
            read = true;
        }
        return settings;
    }

    /** Forgets the switches and what was recorded, so that a test can run JUnit again with others. */
    static synchronized void reset() {
        settings = null;
        read = false;
        recorded.clear();
    }

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        Settings s = settings();
        Class<?> testClass = context.getTestClass().orElse(null);
        if (s == null || testClass == null) return ConditionEvaluationResult.enabled("no GPU memory given");
        if (s.plan()) return ConditionEvaluationResult.disabled("gpu memory plan: nothing runs");
        Method m = context.getTestMethod().orElse(null);
        Decision d = decide(s, name(testClass, m), declared(testClass, m), reads(testClass, m));
        if (m != null || !d.runs()) record(s, d);
        return d.runs() ? ConditionEvaluationResult.enabled(reason(s, d)) : ConditionEvaluationResult.disabled(reason(s, d));
    }

    /** In plan mode, every test method of the plan, decided: the plan is what Gradle's filters and tags left. */
    @Override
    public void testPlanExecutionStarted(TestPlan plan) {
        Settings s = settings();
        if (s == null || !s.plan()) return;
        for (TestIdentifier root : plan.getRoots()) {
            for (TestIdentifier t : plan.getDescendants(root)) {
                if (t.getSource().orElse(null) instanceof MethodSource ms) {
                    Class<?> c = ms.getJavaClass();
                    Method m = ms.getJavaMethod();
                    record(s, decide(s, name(c, m), declared(c, m), reads(c, m)));
                }
            }
        }
    }

    /** What a test loads: its method's models, its class's (a superclass's, when it has none), and its enclosing classes'. */
    static Set<String> declared(Class<?> testClass, Method m) { return entries(testClass, m, Models::value); }

    /** What a test only reads ({@link Models#reads}), from the same places. */
    static Set<String> reads(Class<?> testClass, Method m) { return entries(testClass, m, Models::reads); }

    private static Set<String> entries(Class<?> testClass, Method m, Function<Models, String[]> which) {
        Set<String> out = new LinkedHashSet<>();
        if (m != null && m.getAnnotation(Models.class) != null) out.addAll(List.of(which.apply(m.getAnnotation(Models.class))));
        for (Class<?> c = testClass; c != null; c = c.getEnclosingClass()) {
            if (c.getAnnotation(Models.class) != null) out.addAll(List.of(which.apply(c.getAnnotation(Models.class))));
        }
        return out;
    }

    static Decision decide(Settings s, String test, Set<String> declared, Set<String> reads) {
        Need need = s.needs().need(declared, reads);
        String verdict = !need.known() ? "unknown" : need.bytes() > s.budget() ? "skip" : "run";
        return new Decision(verdict, test, need);
    }

    static String reason(Settings s, Decision d) {
        String budget = ModelNeeds.gb(s.budget()) + " (" + Math.round(SHARE * 100) + "% of " + gb(s.gpuGb()) + " GB)";
        String needs = "needs " + (d.need().atLeast() ? "at least " : "") + ModelNeeds.gb(d.need().bytes());
        return switch (d.verdict()) {
            case "skip" -> needs + ", over the " + budget + ": " + d.need().why();
            case "run" -> needs + ", within the " + budget + ": " + d.need().why();
            default -> "needs an unknown amount (" + d.need().why() + "), so it runs";
        };
    }

    /** Writes a decision to the report, once a test, with its downloads if it runs; and says so if it is skipped. */
    static synchronized void record(Settings s, Decision d) {
        if (!recorded.add(d.test())) return;   // a parameterized test's invocations are decided as the test was
        if (!d.runs()) System.out.println("gpu-memory: skipped " + d.test() + ": " + reason(s, d));
        if (s.report() == null) return;
        StringBuilder lines = new StringBuilder();
        String need = d.need().known() ? String.format(Locale.ROOT, "%s%.1f", d.need().atLeast() ? ">=" : "",
                d.need().bytes() / (double) (1L << 30)) : "?";
        lines.append(String.join("\t", d.verdict(), d.test(), need, d.need().why())).append('\n');
        if (d.runs()) {
            d.need().downloads().forEach((f, revision) ->
                    lines.append(String.join("\t", "fetch", f.repo(), f.path(), revision == null ? "-" : revision)).append('\n'));
            for (var f : d.need().unsized()) {
                String revision = d.need().downloads().get(f);
                lines.append(String.join("\t", "unsized", f.repo(), f.path(), revision == null ? "-" : revision)).append('\n');
            }
        }
        try {
            Files.createDirectories(s.report().toAbsolutePath().getParent());
            Files.writeString(s.report(), lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String name(Class<?> testClass, Method m) {
        String c = testClass.getName().substring(testClass.getPackageName().length() + 1);
        return m == null ? c : c + "#" + m.getName();
    }

    private static String gb(double gb) { return gb == Math.rint(gb) ? String.valueOf((long) gb) : String.valueOf(gb); }

    /** A file's size: its copy's in the cache by {@code cached}, else the Hub's from {@code hub}. */
    static BiFunction<String, String, OptionalLong> sizes(BiFunction<String, String, OptionalLong> cached, Map<ModelNeeds.File, Long> hub) {
        return (repo, path) -> {
            var c = cached.apply(repo, path);
            if (c.isPresent()) return c;
            Long bytes = hub.get(new ModelNeeds.File(repo, path));
            return bytes == null ? OptionalLong.empty() : OptionalLong.of(bytes);
        };
    }

    /** The sizes in a file of {@code repo, file, bytes} lines, tab-separated, as the Hub gave them. */
    static Map<ModelNeeds.File, Long> hubSizes(Path tsv) throws IOException {
        Map<ModelNeeds.File, Long> out = new HashMap<>();
        for (String line : Files.readAllLines(tsv, StandardCharsets.UTF_8)) {
            String[] f = line.split("\t");
            if (f.length != 3) continue;
            try { out.put(new ModelNeeds.File(f[0], f[1]), Long.parseLong(f[2].strip())); }
            catch (NumberFormatException e) { /* a size the Hub didn't give: the file stays of unknown size */ }
        }
        return out;
    }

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
