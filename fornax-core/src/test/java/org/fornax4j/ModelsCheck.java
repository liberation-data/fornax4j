package org.fornax4j;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * {@code ./gradlew checkModels} (part of {@code check}): every integration test declares the models it loads, so that
 * {@code -Pfornax.gpuMemory} can tell what it needs (#1335). An {@code *IT} class is how this build names a test that
 * needs a downloaded model (CONTRIBUTING.md: they skip themselves without one), so each {@code *IT.java} under a
 * module's {@code src/test/java} has a {@link Models}, {@code @Models({})} when it loads none; and every entry of every
 * {@code @Models}, in any test, is a catalogue id or alias or an {@code org/repo/path} Hub file, given as string
 * literals, as the condition reads them. It reads the sources, so it needs nothing compiled but itself.
 */
public final class ModelsCheck {
    /** A Models annotation, with what is between its brackets. */
    private static final Pattern MODELS = Pattern.compile("@(?:org\\.fornax4j\\.)?Models\\s*\\(([^)]*)\\)");
    private static final Pattern LITERALS = Pattern.compile("\\s*(?:\\{\\s*(.*?)\\s*}|(\"[^\"]*\"))\\s*", Pattern.DOTALL);
    private static final Pattern STRING = Pattern.compile("\"([^\"]*)\"");

    private ModelsCheck() {}

    /** Checks the repo at {@code args[0]} against its catalogue; exits 1, listing what's wrong, if anything is. */
    public static void main(String[] args) throws IOException {
        Path root = Path.of(args[0]);
        var needs = ModelNeeds.read(root.resolve("website/src/data/catalog.json"), (r, p) -> OptionalLong.empty());
        List<String> problems = problems(root, needs);
        if (problems.isEmpty()) return;
        System.err.println("checkModels: " + problems.size() + " problem(s) with the models tests declare (@Models, #1335):");
        problems.forEach(p -> System.err.println("  " + p));
        System.exit(1);
    }

    /** What's wrong with the {@code @Models} of the tests in {@code root}'s modules' {@code src/test/java}, a line each. */
    static List<String> problems(Path root, ModelNeeds needs) throws IOException {
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path tests : modules.map(m -> m.resolve("src/test/java")).filter(Files::isDirectory).toList()) {
                try (Stream<Path> files = Files.walk(tests)) { files.filter(f -> f.toString().endsWith(".java")).forEach(sources::add); }
            }
        }
        List<String> out = new ArrayList<>();
        for (Path f : sources.stream().sorted().toList()) {
            String where = root.relativize(f).toString().replace('\\', '/');
            Matcher m = MODELS.matcher(read(f));
            boolean any = false;
            while (m.find()) {
                any = true;
                Matcher literals = LITERALS.matcher(m.group(1));
                if (!literals.matches()) {
                    out.add(where + ": @Models" + "(" + m.group(1).strip() + ") isn't string literals");   // split, not to match itself
                    continue;
                }
                Matcher s = STRING.matcher(literals.group(1) != null ? literals.group(1) : literals.group(2));
                while (s.find()) needs.problem(s.group(1)).ifPresent(p -> out.add(where + ": " + p));
            }
            if (!any && f.getFileName().toString().endsWith("IT.java")) {
                out.add(where + ": an integration test with no @Models: name the models it loads, or @Models({}) if none");
            }
        }
        return out;
    }

    private static String read(Path f) {
        try { return Files.readString(f); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
