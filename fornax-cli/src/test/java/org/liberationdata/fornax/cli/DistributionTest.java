package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/** The CLI's distribution zip, as a release publishes it. */
class DistributionTest {
    static final Path REPO = Path.of(System.getProperty("fornax.repo", ".."));

    /**
     * The repository's LICENSE and NOTICE are at its top, beside bin/ and lib/, so whoever passes the CLI on has them to
     * pass on too, as Apache-2.0 §4 asks (#325).
     */
    @Test void zipHasTheLicenceAndNoticeAtItsTop() throws Exception {
        try (ZipFile zip = new ZipFile(InstallScriptTest.ZIP.toFile())) {
            for (String name : new String[] {"LICENSE", "NOTICE"}) {
                ZipEntry e = zip.getEntry("fornax-cli-" + InstallScriptTest.VERSION + "/" + name);
                assertNotNull(e, InstallScriptTest.ZIP + " has no " + name + " at its top");
                try (var in = zip.getInputStream(e)) {
                    assertArrayEquals(Files.readAllBytes(REPO.resolve(name)), in.readAllBytes(), name + " isn't the repository's");
                }
            }
        }
    }
}
