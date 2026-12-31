package org.fornax4j.cli;

import org.fornax4j.api.internal.AccountHome;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * The tests' stand-in for the account's home (#1261), an {@link AccountHome.Source}: a test can't write in the real
 * account's home, so a child JVM is told the fake account's by the file {@value #FILE} in its {@code user.home}, which
 * the test writes ({@link #point}). Where there is no such file (every in-JVM test, whose {@code user.home} is the
 * real one) it gives none: on the tests' class path fornax-core's stand-in ({@code org.fornax4j.hub.TestAccountHome})
 * then answers, and in a JVM without that one the OS's record is used. It is in the test sources alone, with its
 * {@code META-INF/services} file; the build fails a published jar that holds either. A child JVM started through the
 * launcher gets it from {@link #lib}, the distribution's jars and a jar of it.
 */
public final class TestAccountHome implements AccountHome.Source {
    /** The file in {@code user.home} that names the fake account's home. */
    static final String FILE = ".fornax-test-account";

    @Override
    public String home() {
        String home = System.getProperty("user.home");
        if (home == null) return null;
        Path f = Path.of(home, FILE);
        try {
            return Files.isRegularFile(f) ? Files.readString(f).strip() : null;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * In place of {@code /} for the launchers installed for all users: an empty folder beside the fake account's home,
     * so that a child JVM never runs the machine's own {@code /usr/bin/fornax}; none where there is no fake account.
     */
    @Override
    public String systemRoot() {
        String home = home();
        return home == null ? null : Path.of(home).resolveSibling("no-system-install").toString();
    }

    /** Makes {@code account} the account's home for a JVM whose {@code user.home} is {@code home}. */
    static void point(Path home, Path account) throws IOException {
        Files.createDirectories(home);
        Files.writeString(home.resolve(FILE), account.toString());
    }

    /**
     * A folder of jars for {@code FORNAX_CLI_LIB} in {@code tmp}: links to {@code install}'s {@code lib/} jars, and a
     * jar of this class and its services file, so a launcher's JVM takes the stand-in too.
     */
    static Path lib(Path tmp, Path install) throws IOException {
        Path lib = tmp.resolve("test-lib");
        if (Files.isDirectory(lib)) return lib;
        Files.createDirectories(lib);
        try (var jars = Files.list(install.resolve("lib"))) {
            for (Path jar : jars.toList()) Files.createSymbolicLink(lib.resolve(jar.getFileName()), jar.toAbsolutePath());
        }
        String service = "META-INF/services/" + AccountHome.Source.class.getName();
        String cls = TestAccountHome.class.getName().replace('.', '/') + ".class";
        try (var out = new JarOutputStream(Files.newOutputStream(lib.resolve("fornax-test-account.jar")));
             InputStream in = TestAccountHome.class.getClassLoader().getResourceAsStream(cls)) {
            out.putNextEntry(new JarEntry(cls));
            in.transferTo(out);
            out.putNextEntry(new JarEntry(service));
            out.write((TestAccountHome.class.getName() + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return lib;
    }
}
