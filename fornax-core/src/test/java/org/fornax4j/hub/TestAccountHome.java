package org.fornax4j.hub;

import org.fornax4j.api.internal.AccountHome;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * The tests' stand-in for the account's home (#1261), an {@link AccountHome.Source}: a folder of its own for this
 * test JVM, made on first use and deleted at exit, so that a test of the shared server's sets
 * ({@link FornaxHome#accountSets}) reads neither the real account's home nor its install record. In the test sources
 * alone, with its {@code META-INF/services} file; the build fails a published jar that holds either.
 */
public final class TestAccountHome implements AccountHome.Source {
    /** The fake account's home. */
    static final Path HOME = make();

    @Override public String home() { return HOME.toString(); }

    /** In place of {@code /} for the launchers installed for all users: a folder in the fake home, with none in it. */
    @Override public String systemRoot() { return HOME.resolve("no-system-install").toString(); }

    /**
     * {@link FornaxHome#sets()}, where every app keeps fine-tune sets (#1261), checked to be in this stand-in's home:
     * a test that keeps sets there removes them after ({@link #clearSets}), as the folder is the JVM's, not the test's.
     */
    public static Path sets() {
        Path sets = FornaxHome.sets();
        if (!sets.equals(org.fornax4j.api.SharedLocations.accountSets(System.getProperty("os.name"), HOME.toString())))
            throw new IllegalStateException("the sets are in " + sets + ", not the tests' account home " + HOME);
        return sets;
    }

    /** Removes the fine-tune sets a test kept in {@link #sets()}, and the folder. */
    public static void clearSets() throws IOException {
        Path sets = sets();
        if (!Files.exists(sets)) return;
        try (Stream<Path> all = Files.walk(sets)) {
            for (Path p : all.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    private static Path make() {
        try {
            Path home = Files.createTempDirectory("fornax-test-account");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try (Stream<Path> all = Files.walk(home)) {
                    all.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                } catch (IOException ignored) {
                    // left in the temp folder
                }
            }));
            return home;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
