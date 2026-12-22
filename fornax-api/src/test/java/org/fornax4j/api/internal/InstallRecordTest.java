package org.fornax4j.api.internal;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link InstallRecord}'s reading of a record's JSON and its install home. Its checks on the file and the launcher
 * it names are SharedServerTest's, where the lookup that uses them is.
 */
class InstallRecordTest {
    /** install.sh's record, as it writes it, read in full; a field a later writer adds is left alone. */
    @Test void readsWhatInstallShWrites() {
        var r = InstallRecord.parse("""
                {
                  "format": 1,
                  "launcher": "/home/jo/.local/share/fornax/fornax-cli-0.4.7/bin/fornax",
                  "version": "0.4.7",
                  "installedBy": "install.sh",
                  "installedAt": "2026-12-23T01:02:03Z",
                  "later": {"x": [1, 2]}
                }
                """);
        assertEquals(new InstallRecord(Path.of("/home/jo/.local/share/fornax/fornax-cli-0.4.7/bin/fornax"), "0.4.7",
                "install.sh"), r);
    }

    /** Only format and launcher are needed; the others may be left out or null. */
    @Test void theOtherFieldsMayBeLeftOutOrNull() {
        var r = InstallRecord.parse("{\"format\": 1, \"launcher\": \"/opt/fornax/bin/fornax\", \"version\": null}");
        assertEquals(new InstallRecord(Path.of("/opt/fornax/bin/fornax"), null, null), r);
    }

    /** An older record's line, which records no longer have, is ignored as any unknown field is, a string or not. */
    @Test void anOlderRecordsLineIsIgnored() {
        for (String line : new String[] {"\"0.4\"", "null", "4"})
            assertEquals(new InstallRecord(Path.of("/f"), "0.4.7", "install.sh"), InstallRecord.parse("{\"format\": 1, "
                    + "\"launcher\": \"/f\", \"version\": \"0.4.7\", \"line\": " + line
                    + ", \"installedBy\": \"install.sh\"}"), line);
    }

    /** An installer's name that isn't a short word is read as none, so a server never repeats it. */
    @Test void anInstallerThatIsntAShortNameIsNone() {
        for (String by : new String[] {"Install.sh", "", "a b", "x".repeat(33), "-dnf", "install.sh\n"})
            assertNull(InstallRecord.parse("{\"format\": 1, \"launcher\": \"/f\", \"installedBy\": "
                    + Json.quote(by) + "}").installedBy(), by);
        assertEquals("dnf", InstallRecord.parse("{\"format\": 1, \"launcher\": \"/f\", \"installedBy\": \"dnf\"}")
                .installedBy());
    }

    /** A format but 1 is no record, whatever else it says: its fields may mean something else. */
    @Test void anotherFormatIsRefused() {
        for (String f : new String[] {"2", "0", "1.0", "\"1\"", "null"}) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> InstallRecord.parse("{\"format\": " + f + ", \"launcher\": \"/f\"}"), f);
            assertTrue(e.getMessage().contains("format"), e.getMessage());
        }
    }

    /** install.sh's resolution: FORNAX_HOME, else XDG_DATA_HOME/fornax, else ~/.local/share/fornax; none on Windows. */
    @Test void theInstallHomeIsInstallShs() {
        Map<String, String> none = Map.of();
        assertEquals(Path.of("/home/jo/.local/share/fornax"),
                InstallRecord.home(none::get, "Linux", "/home/jo").orElseThrow());
        assertEquals(Path.of("/home/jo/.local/share/fornax"),
                InstallRecord.home(none::get, "Mac OS X", "/home/jo").orElseThrow(), "the Mac's as Linux's");
        assertEquals(Path.of("/xdg/fornax"),
                InstallRecord.home(Map.of("XDG_DATA_HOME", "/xdg")::get, "Linux", "/home/jo").orElseThrow());
        assertEquals(Path.of("/opt/fx"), InstallRecord.home(Map.of("FORNAX_HOME", "/opt/fx", "XDG_DATA_HOME",
                "/xdg")::get, "Linux", "/home/jo").orElseThrow());
        assertEquals(Path.of("/xdg/fornax"), InstallRecord.home(Map.of("FORNAX_HOME", " /opt/fx", "XDG_DATA_HOME",
                "/xdg")::get, "Linux", "/home/jo").orElseThrow(),
                "not stripped: install.sh takes it as unset too");
        assertEquals(Path.of("/home/jo/.local/share/fornax"), InstallRecord.home(Map.of("FORNAX_HOME", "fx",
                "XDG_DATA_HOME", "")::get, "Linux", "/home/jo").orElseThrow(), "one not a full path is unset");
        assertTrue(InstallRecord.home(none::get, "Windows 11", "C:\\Users\\jo").isEmpty());
    }
}
