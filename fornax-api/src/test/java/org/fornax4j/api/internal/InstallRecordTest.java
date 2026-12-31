package org.fornax4j.api.internal;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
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
    /** A movable app's record names its folder (#1457): by a full path, else the record isn't taken. */
    @Test void anAppIsNamedByItsFullPath() {
        var r = InstallRecord.parse("{\"format\": 1, \"launcher\": \"/u/s/fornax\", \"installedBy\": "
                + "\"fornax-studio\", \"app\": \"/Applications/Fornax Studio.app\"}");
        assertEquals(Path.of("/Applications/Fornax Studio.app"), r.app());
        assertNull(InstallRecord.parse("{\"format\": 1, \"launcher\": \"/f\"}").app(), "none for an installer's");
        var e = assertThrows(IllegalArgumentException.class, () -> InstallRecord.parse(
                "{\"format\": 1, \"launcher\": \"/f\", \"app\": \"Fornax Studio.app\"}"));
        assertEquals("names an app that isn't a full path", e.getMessage());
    }

    @Test void anotherFormatIsRefused() {
        for (String f : new String[] {"2", "0", "1.0", "\"1\"", "null"}) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> InstallRecord.parse("{\"format\": " + f + ", \"launcher\": \"/f\"}"), f);
            assertTrue(e.getMessage().contains("format"), e.getMessage());
        }
    }

    /**
     * install.sh's resolution: FORNAX_HOME, else ~/.local/share/fornax under the account's home, which XDG_DATA_HOME
     * no longer moves (#1261); none on Windows.
     */
    @Test void theInstallHomeIsInstallShs() {
        Map<String, String> none = Map.of();
        assertEquals(Path.of("/home/jo/.local/share/fornax"),
                InstallRecord.home(none::get, "Linux", "/home/jo").orElseThrow());
        assertEquals(Path.of("/home/jo/.local/share/fornax"),
                InstallRecord.home(none::get, "Mac OS X", "/home/jo").orElseThrow(), "the Mac's as Linux's");
        assertEquals(Path.of("/home/jo/.local/share/fornax"),
                InstallRecord.home(Map.of("XDG_DATA_HOME", "/xdg")::get, "Linux", "/home/jo").orElseThrow(),
                "XDG_DATA_HOME no longer moves it");
        assertEquals(Path.of("/opt/fx"), InstallRecord.home(Map.of("FORNAX_HOME", "/opt/fx", "XDG_DATA_HOME",
                "/xdg")::get, "Linux", "/home/jo").orElseThrow());
        assertEquals(Path.of("/home/jo/.local/share/fornax"), InstallRecord.home(Map.of("FORNAX_HOME", " /opt/fx")::get,
                "Linux", "/home/jo").orElseThrow(), "not stripped: install.sh takes it as unset too");
        assertEquals(Path.of("/home/jo/.local/share/fornax"), InstallRecord.home(Map.of("FORNAX_HOME", "fx")::get,
                "Linux", "/home/jo").orElseThrow(), "one not a full path is unset");
        assertTrue(InstallRecord.home(none::get, "Windows 11", "C:\\Users\\jo").isEmpty());
    }

    /**
     * Where apps look: the account's install home first, then XDG_DATA_HOME's, where install.sh installed up to 0.4.8,
     * as a legacy place; FORNAX_HOME alone when it is set.
     */
    @Test void appsLookInTheAccountsThenTheLegacyXdgPlace() {
        assertEquals(List.of(Path.of("/home/jo/.local/share/fornax")),
                InstallRecord.homes(Map.<String, String>of()::get, "Linux", "/home/jo"));
        assertEquals(List.of(Path.of("/home/jo/.local/share/fornax"), Path.of("/xdg/fornax")),
                InstallRecord.homes(Map.of("XDG_DATA_HOME", "/xdg")::get, "Linux", "/home/jo"));
        assertEquals(List.of(Path.of("/home/jo/.local/share/fornax")),
                InstallRecord.homes(Map.of("XDG_DATA_HOME", "/home/jo/.local/share")::get, "Linux", "/home/jo"),
                "the same place once");
        assertEquals(List.of(Path.of("/home/jo/.local/share/fornax")),
                InstallRecord.homes(Map.of("XDG_DATA_HOME", "xdg")::get, "Linux", "/home/jo"), "not a full path");
        assertEquals(List.of(Path.of("/opt/fx")),
                InstallRecord.homes(Map.of("FORNAX_HOME", "/opt/fx", "XDG_DATA_HOME", "/xdg")::get, "Linux", "/home/jo"));
        assertTrue(InstallRecord.homes(Map.of("XDG_DATA_HOME", "/xdg")::get, "Windows 11", "C:\\Users\\jo").isEmpty());
    }

    /**
     * Where the record is (#1261): the account's ~/.local/share/fornax, whatever FORNAX_HOME says, as install.sh writes
     * it there; then one legacy place, read only when the account's has none: FORNAX_HOME, where install.sh up to 0.4.8
     * wrote it, else XDG_DATA_HOME's. None on Windows.
     */
    @Test void theRecordIsInTheAccountsHomeThenALegacyPlace() {
        Path account = Path.of("/home/jo/.local/share/fornax");
        assertEquals(account, InstallRecord.recordHome("Linux", "/home/jo").orElseThrow());
        assertTrue(InstallRecord.recordHome("Windows 11", "C:\\Users\\jo").isEmpty());
        assertEquals(List.of(account), InstallRecord.recordHomes(Map.<String, String>of()::get, "Linux", "/home/jo"));
        assertEquals(List.of(account, Path.of("/opt/fx")), InstallRecord.recordHomes(Map.of("FORNAX_HOME", "/opt/fx",
                "XDG_DATA_HOME", "/xdg")::get, "Linux", "/home/jo"), "FORNAX_HOME's after the account's, not XDG's");
        assertEquals(List.of(account, Path.of("/xdg/fornax")),
                InstallRecord.recordHomes(Map.of("XDG_DATA_HOME", "/xdg")::get, "Linux", "/home/jo"));
        assertEquals(List.of(account), InstallRecord.recordHomes(Map.of("FORNAX_HOME", account.toString())::get,
                "Linux", "/home/jo"), "the same place once");
        assertEquals(List.of(account, Path.of("/xdg/fornax")), InstallRecord.recordHomes(Map.of("FORNAX_HOME", "fx",
                "XDG_DATA_HOME", "/xdg")::get, "Linux", "/home/jo"), "a FORNAX_HOME not a full path is unset");
        assertTrue(InstallRecord.recordHomes(Map.of("FORNAX_HOME", "/opt/fx")::get, "Windows 11", "C:\\Users\\jo")
                .isEmpty());
    }
}
