package org.fornax4j.cli;

import org.fornax4j.api.internal.AccountHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Where {@code fornax server} keeps the client registry (#1450): the account's Fornax4j folder, beside the install
 * record ({@code ~/.local/share/fornax/clients.json}), or the server's data folder where there is none (Windows, or an
 * account whose home the OS can't give). Resolved here from the tests' stand-in for the account's home, never the real
 * one.
 */
class ServerClientsFileTest {
    @TempDir Path tmp;

    @Test void itIsBesideTheInstallRecord() {
        Path home = tmp.resolve("home"), data = tmp.resolve("data");
        assertEquals(home.resolve(".local/share/fornax/clients.json"), Server.clientsFile("Linux", home::toString, data));
        assertEquals(home.resolve(".local/share/fornax/clients.json"), Server.clientsFile("Mac OS X", home::toString, data));
    }

    @Test void whereThereIsNoSuchFolderItIsInTheDataFolder() {
        Path data = tmp.resolve("data");
        assertEquals(data.resolve("clients.json"), Server.clientsFile("Windows 11", () -> {
            throw new AssertionError("the home isn't asked for on Windows");
        }, data));
        assertEquals(data.resolve("clients.json"), Server.clientsFile("Linux", () -> {
            throw new AccountHome.Unknown("no passwd entry", null);
        }, data), "a home the OS can't give");
    }

    /** The server's own wiring takes the account's home from the OS's record: here, the tests' stand-in. */
    @Test void theServerTakesTheAccountsHomeNeverUserHome() {
        Path data = tmp.resolve("data");
        Path file = Server.clientsFile(data);
        assertEquals(Path.of(AccountHome.home(), ".local/share/fornax/clients.json"), file);
        assertFalse(file.startsWith(Path.of(System.getProperty("user.home"), ".local")),
                "the stand-in's home, not the real one: " + file);
    }
}
