package org.fornax4j.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The person's own folders, from {@code user-dirs.dirs} on Linux and the standard ones on a Mac (fornax-studio#321): a
 * temp home and config folder every time, never the real ones.
 */
class UserFoldersTest {
    @TempDir Path home;

    private static final UnaryOperator<String> NO_ENV = k -> null;

    private Map<UserFolders.Folder, Path> linux(UnaryOperator<String> env) { return UserFolders.of(UserFolders.Os.XDG, env, home); }

    private void dirs(Path config, String text) throws Exception {
        Files.createDirectories(config);
        Files.writeString(config.resolve("user-dirs.dirs"), text);
    }

    @Test void localisedNamesAreTakenFromUserDirs() throws Exception {
        dirs(home.resolve(".config"), """
                # This file is written by xdg-user-dirs-update
                # If you want to change or add directories, just edit the line you're
                XDG_DESKTOP_DIR="$HOME/Schreibtisch"
                XDG_PICTURES_DIR="$HOME/Bilder"
                XDG_VIDEOS_DIR="/media/filme"
                XDG_MUSIC_DIR="$HOME/Musik"
                XDG_DOCUMENTS_DIR="$HOME/Dokumente"
                """);
        var f = linux(NO_ENV);
        assertEquals(home.resolve("Bilder"), f.get(UserFolders.Folder.PICTURES));
        assertEquals(Path.of("/media/filme"), f.get(UserFolders.Folder.VIDEOS), "an absolute path, as it is");
        assertEquals(home.resolve("Musik"), f.get(UserFolders.Folder.MUSIC));
        assertEquals(home.resolve("Dokumente"), f.get(UserFolders.Folder.DOCUMENTS));
    }

    @Test void aMissingFileGivesTheDefaults() {
        var f = linux(NO_ENV);
        assertEquals(home.resolve("Pictures"), f.get(UserFolders.Folder.PICTURES));
        assertEquals(home.resolve("Videos"), f.get(UserFolders.Folder.VIDEOS));
        assertEquals(home.resolve("Music"), f.get(UserFolders.Folder.MUSIC));
        assertEquals(home.resolve("Documents"), f.get(UserFolders.Folder.DOCUMENTS));
    }

    @Test void aMissingEntryGivesItsDefaultAndTheOthersAreRead() throws Exception {
        dirs(home.resolve(".config"), "XDG_PICTURES_DIR=\"$HOME/Fotos\"\n");
        var f = linux(NO_ENV);
        assertEquals(home.resolve("Fotos"), f.get(UserFolders.Folder.PICTURES));
        assertEquals(home.resolve("Music"), f.get(UserFolders.Folder.MUSIC));
    }

    /** The spec's "disabled": a folder set to the home itself is the default, never the home. */
    @Test void anEntryThatIsTheHomeGivesTheDefault() throws Exception {
        dirs(home.resolve(".config"), "XDG_PICTURES_DIR=\"$HOME\"\nXDG_MUSIC_DIR=\"$HOME/\"\nXDG_VIDEOS_DIR=\"" + home + "\"\n");
        var f = linux(NO_ENV);
        assertEquals(home.resolve("Pictures"), f.get(UserFolders.Folder.PICTURES));
        assertEquals(home.resolve("Music"), f.get(UserFolders.Folder.MUSIC));
        assertEquals(home.resolve("Videos"), f.get(UserFolders.Folder.VIDEOS), "the home as an absolute path, too");
    }

    @Test void quotingAsXdgUserDirsReadsIt() {
        var p = UserFolders.parse("""
                XDG_PICTURES_DIR="$HOME/My \\"Best\\" Pictures"
                XDG_MUSIC_DIR=$HOME/Unquoted
                XDG_VIDEOS_DIR="Relative/Videos"
                XDG_DOCUMENTS_DIR="$HOME/Docs"
                XDG_DOCUMENTS_DIR="$HOME/Later Docs"
                XDG_DOWNLOAD_DIR="$HOME/unterminated
                XDG_TEMPLATES_DIR="$HOMEtemplates"
                XDG_PUBLICSHARE_DIR = "$HOME/Spaced Out"   # a comment after
                XDG_DESKTOP_DIR="$HOME/Desk"
                XDG_DESKTOP_DIR="${HOME}/Other"
                """, home);
        assertEquals(home.resolve("My \"Best\" Pictures"), p.get("XDG_PICTURES_DIR"), "a backslash quotes the next character");
        assertNull(p.get("XDG_MUSIC_DIR"), "unquoted: passed over");
        assertNull(p.get("XDG_VIDEOS_DIR"), "relative: passed over");
        assertEquals(home.resolve("Later Docs"), p.get("XDG_DOCUMENTS_DIR"), "a later line wins");
        assertNull(p.get("XDG_DOWNLOAD_DIR"), "no closing quote: passed over");
        assertNull(p.get("XDG_TEMPLATES_DIR"), "$HOME must be the whole first part");
        assertEquals(home.resolve("Spaced Out"), p.get("XDG_PUBLICSHARE_DIR"), "spaces round = are allowed");
        assertEquals(home.resolve("Desk"), p.get("XDG_DESKTOP_DIR"), "a later line in another form doesn't undo an earlier one");
    }

    @Test void xdgConfigHomeIsReadWhereItIsAFullPath(@TempDir Path config) throws Exception {
        dirs(config, "XDG_PICTURES_DIR=\"$HOME/Images\"\n");
        dirs(home.resolve(".config"), "XDG_PICTURES_DIR=\"$HOME/Wrong\"\n");
        assertEquals(home.resolve("Images"), linux(k -> k.equals("XDG_CONFIG_HOME") ? config.toString() : null)
                .get(UserFolders.Folder.PICTURES));
        assertEquals(home.resolve("Wrong"), linux(k -> k.equals("XDG_CONFIG_HOME") ? "relative/config" : null)
                .get(UserFolders.Folder.PICTURES), "a relative one is ignored, as the base-dir spec says");
        assertEquals(home.resolve("Wrong"), linux(k -> k.equals("XDG_CONFIG_HOME") ? " " : null).get(UserFolders.Folder.PICTURES));
    }

    @Test void aMacHasItsStandardFoldersAndWindowsNoneYet() throws Exception {
        dirs(home.resolve(".config"), "XDG_PICTURES_DIR=\"$HOME/Bilder\"\n");
        var mac = UserFolders.of(UserFolders.Os.of("Mac OS X"), NO_ENV, home);
        assertEquals(home.resolve("Pictures"), mac.get(UserFolders.Folder.PICTURES), "user-dirs.dirs isn't read on a Mac");
        assertEquals(home.resolve("Movies"), mac.get(UserFolders.Folder.VIDEOS));
        assertEquals(home.resolve("Music"), mac.get(UserFolders.Folder.MUSIC));
        assertEquals(home.resolve("Documents"), mac.get(UserFolders.Folder.DOCUMENTS));
        var windows = UserFolders.of(UserFolders.Os.of("Windows 11"), NO_ENV, home);
        for (var f : UserFolders.Folder.values()) assertNull(windows.get(f), "no guess on Windows: " + f);
        assertEquals(UserFolders.Os.XDG, UserFolders.Os.of("Linux"));
    }
}
