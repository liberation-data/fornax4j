package org.fornax4j;

import org.junit.jupiter.api.Nested;
import org.junit.platform.commons.annotation.Testable;
import org.junit.platform.commons.support.AnnotationSupport;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * {@code ./gradlew checkModels} (part of {@code check}): every test of every integration test declares the models it
 * loads, so that {@code -Pfornax.gpuMemory} can tell what it needs (#1335). An {@code *IT} class is how this build names
 * a test that needs a downloaded model (CONTRIBUTING.md: they skip themselves without one), so each test method of each
 * {@code *IT} class, its {@code @Nested} classes' and the ones it inherits included, is covered by a {@link Models} on
 * the method, its class (or a superclass) or a class it is nested in; {@code @Models({})} when it loads none. And every
 * entry of every {@code @Models} met on the way, what it loads and what it reads, is a catalogue id or alias or an
 * {@code org/repo/path[@revision]} Hub file. It reads the compiled tests of every module, as JUnit finds their tests,
 * without initialising them.
 */
public final class ModelsCheck {
    private ModelsCheck() {}

    /**
     * Checks the {@code *IT} classes under the test class folders {@code args[1..]} against the catalogue at
     * {@code args[0]}; exits 1, listing what's wrong, if anything is. They load from this JVM's class path.
     */
    public static void main(String[] args) throws IOException {
        var needs = ModelNeeds.read(Path.of(args[0]), (r, p) -> OptionalLong.empty());
        Set<String> names = new TreeSet<>();
        for (String dir : Arrays.asList(args).subList(1, args.length)) names.addAll(integrationTests(Path.of(dir)));
        List<Class<?>> classes = new ArrayList<>();
        for (String name : names) {
            try { classes.add(Class.forName(name, false, ModelsCheck.class.getClassLoader())); }
            catch (ClassNotFoundException e) { throw new IllegalStateException(name + " isn't on the class path", e); }
        }
        List<String> problems = problems(classes, needs);
        System.out.println("checkModels: " + classes.size() + " integration test classes");
        if (problems.isEmpty()) return;
        System.err.println("checkModels: " + problems.size() + " problem(s) with the models tests declare (@Models, #1335):");
        problems.forEach(p -> System.err.println("  " + p));
        System.exit(1);
    }

    /** The top-level {@code *IT} classes compiled under {@code dir}, by name. */
    static List<String> integrationTests(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> files = Files.walk(dir)) {
            return files.map(f -> dir.relativize(f).toString().replace('\\', '/'))
                    .filter(f -> f.endsWith("IT.class") && !f.contains("$"))
                    .map(f -> f.substring(0, f.length() - ".class".length()).replace('/', '.')).toList();
        }
    }

    /** What's wrong with the {@code @Models} of these test classes, a line each. */
    static List<String> problems(List<Class<?>> classes, ModelNeeds needs) {
        List<String> out = new ArrayList<>();
        Set<String> bad = new HashSet<>();
        for (Class<?> c : classes) check(c, needs, out, bad);
        return out;
    }

    /** A test class, as JUnit runs it: its test methods, its superclasses' included, then its {@code @Nested} classes. */
    private static void check(Class<?> c, ModelNeeds needs, List<String> out, Set<String> bad) {
        if (!Modifier.isAbstract(c.getModifiers())) {
            for (Method m : testMethods(c)) {
                boolean covered = m.isAnnotationPresent(Models.class);
                for (Class<?> k = c; k != null && !covered; k = k.getEnclosingClass()) covered = k.isAnnotationPresent(Models.class);
                if (!covered) out.add(GpuMemoryCondition.name(c, m) + ": no @Models on it, its class or a class it is in: "
                        + "name the models it loads, or @Models({}) if none");
                Set<String> entries = new LinkedHashSet<>(GpuMemoryCondition.declared(c, m));
                entries.addAll(GpuMemoryCondition.reads(c, m));
                for (String e : entries) {   // each bad name once, at the first test that declares it
                    needs.problem(e).filter(bad::add).ifPresent(p -> out.add(GpuMemoryCondition.name(c, m) + ": " + p));
                }
            }
        }
        for (Class<?> n : c.getDeclaredClasses()) if (n.isAnnotationPresent(Nested.class)) check(n, needs, out, bad);
    }

    /** A class's test methods, its superclasses' included, as JUnit finds them: annotated with a {@code @Testable} one. */
    static List<Method> testMethods(Class<?> testClass) {
        List<Method> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Class<?> c = testClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isPrivate(m.getModifiers()) || m.isSynthetic()) continue;
                if (seen.add(m.getName() + Arrays.toString(m.getParameterTypes())) && AnnotationSupport.isAnnotated(m, Testable.class)) out.add(m);
            }
        }
        out.sort(java.util.Comparator.comparing(Method::getName));
        return out;
    }
}
