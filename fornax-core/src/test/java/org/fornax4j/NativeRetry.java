package org.fornax4j;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * For the engines' tests of a native lookup that fails, then is tried again (#1262), other modules' too. The child, a
 * JVM of its own, so that nothing in it has loaded a library before, starts where no Fornax library can be found
 * ({@code fornax.library.path} an empty folder, no {@code FORNAX_LIBRARY_PATH}, no natives jar on its class path). It
 * {@link #attempt}s each use twice and prints how each went; then, given {@code -Dfornax.test.libraries=<dir>}, points
 * the lookup there and tries again ({@link #findable}).
 */
public final class NativeRetry {
    private NativeRetry() {}

    /** Where the test JVM's built libraries are, if {@code library} is among them: for the child's second half. */
    public static String builtLibraries(String library) {
        String libs = System.getProperty("fornax.library.path");
        return libs != null && new File(libs, System.mapLibraryName(library)).isFile() ? libs : null;
    }

    /**
     * Runs {@code main} in a fresh JVM where no library can be found, with {@code libraries} (or null) for its second
     * half, and returns what it printed. Skipped when it found {@code library} all the same.
     */
    public static String run(Class<?> main, Path empty, String library, String libraries, String... args) throws Exception {
        String classPath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(e -> !Path.of(e).getFileName().toString().startsWith("fornax-natives-"))
                .collect(Collectors.joining(File.pathSeparator));
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Dfornax.library.path=" + empty, "-Dfornax.allowCpu=true",
                "-Dfornax.test.library=" + library));
        if (libraries != null) cmd.add("-Dfornax.test.libraries=" + libraries);
        cmd.addAll(List.of("-cp", classPath, main.getName()));
        cmd.addAll(List.of(args));
        var pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().remove("FORNAX_LIBRARY_PATH");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(2, TimeUnit.MINUTES), "the child ended");
        System.out.println("---- " + main.getName() + "\n" + out);
        assumeFalse(out.contains("findable: true"), "the child found " + library + " without being pointed at it");
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("findable: false"), out);
        return out;
    }

    /** In the child: whether {@code fornax.test.library} can be found, before anything is tried. */
    public static void before() {
        boolean found;
        try { NativeLibrary.find(System.getProperty("fornax.test.library")); found = true; }
        catch (UnsatisfiedLinkError e) { found = false; }
        System.out.println("findable: " + found);
    }

    /**
     * In the child: points the lookup at {@code fornax.test.libraries}, if given, so the next attempts find the
     * library; false, saying so, when there are none.
     */
    public static boolean findable() {
        String libs = System.getProperty("fornax.test.libraries");
        System.out.println("libraries: " + (libs != null));
        if (libs == null) return false;
        System.setProperty("fornax.library.path", libs);
        return true;
    }

    /** What a use that may throw does, in the child. */
    public interface Use { Object run() throws Throwable; }

    /** In the child: runs it, and prints {@code label: ok} or {@code label: <throwable's class>: <its message>}. */
    public static void attempt(String label, Use use) {
        String said;
        try {
            Object r = use.run();
            said = "ok" + (r == null ? "" : " " + r.toString().replace('\n', ' '));
        } catch (Throwable t) {
            said = t.getClass().getName() + ": " + String.valueOf(t.getMessage()).replace('\n', ' ');
        }
        System.out.println(label + ": " + said);
    }

    /** What the attempts called {@code label} said, in order. */
    public static List<String> said(String out, String label) {
        return out.lines().filter(l -> l.startsWith(label + ": ")).map(l -> l.substring(label.length() + 2)).toList();
    }

    /**
     * That the first two attempts called {@code label} each failed with an {@link UnsatisfiedLinkError} saying the
     * library {@code library} can't be found, the same words both times, and that the child never saw a class fail to
     * initialise.
     */
    public static void assertFailedAlikeTwice(String out, String label, String library) {
        List<String> said = said(out, label);
        assertTrue(said.size() >= 2, label + " tried twice: " + out);
        String first = said.get(0);
        assertTrue(first.startsWith(UnsatisfiedLinkError.class.getName() + ": "), label + ": " + first);
        assertTrue(first.contains("could not find " + System.mapLibraryName(library)), label + ": " + first);
        assertEquals(first, said.get(1), label + ": the second time, the same reason");
        assertFalse(out.contains("NoClassDefFoundError") || out.contains("ExceptionInInitializerError"), out);
    }

    /** That the attempt called {@code label} after the library was findable succeeded (its third). */
    public static void assertThenSucceeded(String out, String label) {
        assertTrue(out.contains("libraries: true"), out);
        List<String> said = said(out, label);
        assertEquals(3, said.size(), label + ": " + out);
        assertTrue(said.get(2).startsWith("ok"), label + " once findable: " + said.get(2));
    }
}
