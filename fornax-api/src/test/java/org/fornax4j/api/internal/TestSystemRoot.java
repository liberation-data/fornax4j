package org.fornax4j.api.internal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * fornax-api's tests' {@link AccountHome.Source}: an empty folder of this JVM's in place of {@code /} for the launchers
 * installed for all users (#1457), so that no test that connects through {@code Environment.current()} can run the
 * machine's own {@code /usr/bin/fornax}. It gives no home, so the account's home is still the OS's, as these tests
 * check. In the test sources alone, with its {@code META-INF/services} file; the build fails a published jar that holds
 * either.
 */
public final class TestSystemRoot implements AccountHome.Source {
    /** The stand-in for {@code /}: made on first use, with nothing in it. */
    static final Path ROOT = make();

    @Override public String home() { return null; }

    @Override public String systemRoot() { return ROOT.toString(); }

    private static Path make() {
        try {
            Path root = Files.createTempDirectory("fornax-test-no-system-install");
            root.toFile().deleteOnExit();
            return root;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
