package org.fornax4j.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Where each kind of output is saved (fornax-studio#321): places, their checks, the order a folder is chosen in, the
 * permissions of what Studio makes, and FORNAX_STUDIO_STATE. Every folder is under a temp dir: never the person's own.
 */
class SaveFoldersTest {
    @TempDir Path dir;

    private Path settings() { return dir.resolve("state").resolve(MemorySetting.FILE); }

    private Path outputs() { return dir.resolve("home").resolve("outputs"); }

    private SaveFolders folders(boolean homeSet) {
        return new SaveFolders(settings(), outputs(), homeSet,
                UserFolders.of(UserFolders.Os.XDG, k -> null, dir.resolve("person")));
    }

    private static String add(SaveFolders f, Path folder) throws IOException {
        return (String) f.change(Json.obj("add", folder.toString())).get("added");
    }

    private static boolean posix(Path p) { return SaveFolders.posix(p); }

    private static String mode(Path p) throws IOException { return PosixFilePermissions.toString(Files.getPosixFilePermissions(p)); }

    @Test void theRequestsPlaceThenTheKindsThenTheOutputs() throws Exception {
        var f = folders(false);
        Path chosen = Files.createDirectories(dir.resolve("chosen")), asked = Files.createDirectories(dir.resolve("asked"));
        String kindPlace = add(f, chosen), askedPlace = add(f, asked);
        assertEquals(outputs(), f.resolve(SaveFolders.Kind.IMAGE, null).path(), "4: the default, for now the outputs");
        assertTrue(f.resolve(SaveFolders.Kind.IMAGE, null).studioMade());

        f.change(Json.obj("kind", "image", "place", kindPlace));
        assertEquals(chosen.toRealPath(), f.resolve(SaveFolders.Kind.IMAGE, null).path(), "3: Settings → Files' choice");
        assertFalse(f.resolve(SaveFolders.Kind.IMAGE, null).studioMade());
        assertEquals(outputs(), f.resolve(SaveFolders.Kind.VIDEO, null).path(), "only for its kind");

        assertEquals(asked.toRealPath(), f.resolve(SaveFolders.Kind.IMAGE, askedPlace).path(), "2: the request's saveTo");
        assertEquals(asked.toRealPath(), f.resolve(SaveFolders.Kind.VIDEO, askedPlace).path());

        f.change(Json.obj("kind", "image", "place", null));
        assertEquals(outputs(), f.resolve(SaveFolders.Kind.IMAGE, null).path(), "reset");
    }

    /** 1: FORNAX_STUDIO_HOME keeps everything in its outputs, as before, whatever was saved; nothing can be chosen. */
    @Test void aHomeSetKeepsEverythingInItsOutputs() throws Exception {
        var free = folders(false);
        String place = add(free, Files.createDirectories(dir.resolve("chosen")));
        free.change(Json.obj("kind", "song", "place", place));

        var pinned = folders(true);
        assertEquals(outputs(), pinned.resolve(SaveFolders.Kind.SONG, null).path());
        assertEquals(outputs(), pinned.resolve(SaveFolders.Kind.SONG, place).path(), "saveTo too");
        assertEquals(outputs(), pinned.resolve(SaveFolders.Kind.IMAGE, "no-such-place").path(), "not refused: not asked");
        var e = assertThrows(SaveFolders.Refused.class, () -> pinned.change(Json.obj("add", dir.toString())));
        assertEquals(SaveFolders.Refused.HOME_SET, e.code);
        var status = pinned.status();
        assertEquals(true, status.get("homeSet"));
        assertEquals(List.of(), status.get("places"));
        assertEquals(outputs().toString(), Json.get(status, "kinds", "song", "folder"));
    }

    @Test void aGoneOrUnknownPlaceIsRefusedSayingWhatToDo() throws Exception {
        var f = folders(false);
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        String place = add(f, chosen);
        f.change(Json.obj("kind", "video", "place", place));
        Files.delete(chosen);

        var asked = assertThrows(SaveFolders.Refused.class, () -> f.resolve(SaveFolders.Kind.IMAGE, place));
        assertEquals(SaveFolders.Refused.UNUSABLE, asked.code);
        assertEquals(place, asked.place);
        assertTrue(asked.getMessage().contains("is gone") && asked.getMessage().contains("choose another folder in Save to"),
                asked.getMessage());
        var kind = assertThrows(SaveFolders.Refused.class, () -> f.resolve(SaveFolders.Kind.VIDEO, null));
        assertTrue(kind.getMessage().contains("Settings → Files"), "never written elsewhere instead: " + kind.getMessage());
        var unknown = assertThrows(SaveFolders.Refused.class, () -> f.resolve(SaveFolders.Kind.IMAGE, "not-a-place"));
        assertEquals(SaveFolders.Refused.UNUSABLE, unknown.code);
        assertEquals(false, ((Map<?, ?>) ((List<?>) f.status().get("places")).get(0)).get("usable"));
        assertNull(Json.get(f.status(), "kinds", "video", "folder"), "said as unusable");
    }

    @Test void aPlaceThatCantBeWrittenIsRefused() throws Exception {
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        assumeTrue(posix(chosen));
        var f = folders(false);
        String place = add(f, chosen);
        Files.setPosixFilePermissions(chosen, PosixFilePermissions.fromString("r-x------"));
        try {
            assumeFalse(Files.isWritable(chosen), "root writes anywhere");
            var e = assertThrows(SaveFolders.Refused.class, () -> f.resolve(SaveFolders.Kind.IMAGE, place));
            assertTrue(e.getMessage().startsWith("Studio can't write in " + chosen.toRealPath()), e.getMessage());
        } finally { Files.setPosixFilePermissions(chosen, PosixFilePermissions.fromString("rwx------")); }
    }

    @Test void aPlaceMustBeAFullPathToAWritableFolder() throws Exception {
        var f = folders(false);
        var relative = assertThrows(IllegalArgumentException.class, () -> add(f, Path.of("relative/folder")));
        assertEquals("a folder is given by its full path, not relative/folder", relative.getMessage());
        Path file = Files.writeString(dir.resolve("a-file.txt"), "x");
        var notAFolder = assertThrows(IllegalArgumentException.class, () -> add(f, file));
        assertTrue(notAFolder.getMessage().endsWith("is a file, not a folder"), notAFolder.getMessage());
        assertThrows(IllegalArgumentException.class, () -> f.change(Json.obj("add", "")));
        assertThrows(IllegalArgumentException.class, () -> f.change(Json.obj("add", 3)));
        assertThrows(IllegalArgumentException.class, () -> f.change(Json.obj()));
        assertThrows(IllegalArgumentException.class, () -> f.change(Json.obj("kind", "image", "place", "unknown")));
        assertThrows(IllegalArgumentException.class, () -> f.change(Json.obj("kind", "sculpture", "place", null)));

        Path locked = Files.createDirectories(dir.resolve("locked"));
        if (posix(locked)) {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-x------"));
            try {
                if (!Files.isWritable(locked)) {   // root writes anywhere
                    var e = assertThrows(IllegalArgumentException.class, () -> add(f, locked));
                    assertEquals("Studio can't write in " + locked, e.getMessage());
                }
            } finally { Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------")); }
        }
        assertFalse(Files.exists(settings()), "nothing refused was saved");
    }

    @Test void aNewFolderIsMadeAndOneFolderIsOnePlaceByItsRealPath() throws Exception {
        var f = folders(false);
        Path fresh = dir.resolve("new").resolve("folder");
        String id = add(f, fresh);
        assertTrue(Files.isDirectory(fresh), "made, as it could be");
        Path link = dir.resolve("link");
        try { Files.createSymbolicLink(link, fresh); }
        catch (UnsupportedOperationException | IOException e) { return; }
        assertEquals(id, add(f, link), "the same folder by a link is the same place");
        assertEquals(1, ((List<?>) f.status().get("places")).size());
        assertEquals(fresh.toRealPath().toString(), ((Map<?, ?>) ((List<?>) f.status().get("places")).get(0)).get("folder"));
    }

    @Test void removingAPlaceResetsTheKindsThatChoseIt() throws Exception {
        var f = folders(false);
        String id = add(f, Files.createDirectories(dir.resolve("chosen")));
        f.change(Json.obj("kind", "stem", "place", id));
        f.change(Json.obj("remove", id));
        assertEquals(outputs(), f.resolve(SaveFolders.Kind.STEM, null).path());
        assertEquals(List.of(), f.status().get("places"));
    }

    /** Places share settings.json with the budget and the notes, written whole: nothing else there is lost. */
    @Test void placesKeepWhatElseSettingsHolds() throws Exception {
        MemorySetting.update(settings(), all -> all.put(MemorySetting.KEY, 48.0));
        var f = folders(false);
        add(f, Files.createDirectories(dir.resolve("chosen")));
        assertEquals(48.0, MemorySetting.read(settings()).get(MemorySetting.KEY));
        assertTrue(MemorySetting.read(settings()).get(SaveFolders.KEY) instanceof Map<?, ?>);
    }

    /** The person's folders are said for each kind, ready for the migration to make them the defaults. */
    @Test void eachKindSaysItsOsDefault() {
        var f = folders(false);
        Path person = dir.resolve("person");
        assertEquals(person.resolve("Pictures/Fornax4j").toString(), Json.get(f.status(), "kinds", "image", "osDefault"));
        assertEquals(person.resolve("Videos/Fornax4j").toString(), Json.get(f.status(), "kinds", "video", "osDefault"));
        for (String k : List.of("song", "music", "stem", "speech"))
            assertEquals(person.resolve("Music/Fornax4j").toString(), Json.get(f.status(), "kinds", k, "osDefault"), k);
        assertEquals(person.resolve("Documents/Fornax4j").toString(), Json.get(f.status(), "kinds", "transcript", "osDefault"));
        assertFalse(Files.exists(person), "worked out, never made in this PR");
        var windows = new SaveFolders(null, outputs(), false, UserFolders.of(UserFolders.Os.WINDOWS, k -> null, person));
        assertNull(Json.get(windows.status(), "kinds", "image", "osDefault"));
    }

    @Test void studioMadeFoldersAre0700AndTheirFiles0600() throws Exception {
        assumeTrue(posix(dir));
        var f = folders(false);
        var out = f.resolve(SaveFolders.Kind.IMAGE, null);
        assertEquals("rwx------", mode(out.path()), "the outputs Studio made");
        Path file = out.write("image-1.png", p -> Files.write(p, new byte[] {1, 2, 3}));
        assertEquals("rw-------", mode(file));
        assertEquals(3, Files.size(file));
    }

    @Test void aChosenFolderIsLeftAsItIsAndItsFilesTakeTheUmask() throws Exception {
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        assumeTrue(posix(chosen));
        Files.setPosixFilePermissions(chosen, PosixFilePermissions.fromString("rwxr-xr-x"));
        var f = folders(false);
        String id = add(f, chosen);
        var out = f.resolve(SaveFolders.Kind.IMAGE, id);
        Path file = out.write("image-1.png", p -> Files.write(p, new byte[] {1}));
        assertEquals("rwxr-xr-x", mode(chosen), "the person's folder untouched");
        Path plain = Files.write(chosen.resolve("plain"), new byte[] {1});
        assertEquals(mode(plain), mode(file), "as any file written there: the umask");
    }

    @Test void anExistingOutputsFolderIsLeftAsItIs() throws Exception {
        Files.createDirectories(outputs());
        assumeTrue(posix(outputs()));
        Files.setPosixFilePermissions(outputs(), PosixFilePermissions.fromString("rwxr-x---"));
        assertEquals("rwxr-x---", mode(folders(false).resolve(SaveFolders.Kind.IMAGE, null).path()), "set on create only");
    }

    /** Never over a file already there, the person's own in a folder they chose included; and that file is kept. */
    @Test void aFileAlreadyThereIsNeverWrittenOverNorRemoved() throws Exception {
        var f = folders(false);
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        String id = add(f, chosen);
        for (var out : List.of(f.resolve(SaveFolders.Kind.IMAGE, id), f.resolve(SaveFolders.Kind.IMAGE, null))) {
            Path mine = Files.writeString(out.path().resolve("image-1.png"), "mine");
            Path empty = Files.createFile(out.path().resolve("image-2.png"));
            assertThrows(java.nio.file.FileAlreadyExistsException.class,
                    () -> out.write("image-1.png", p -> Files.write(p, new byte[] {1})));
            assertEquals("mine", Files.readString(mine), out.path().toString());
            assertThrows(IOException.class, () -> out.write("image-2.png", p -> { throw new IOException("failed"); }));
            assertTrue(Files.exists(empty), "an empty file it didn't make is left: " + out.path());
        }
    }

    @Test void aWriterThatFailsPartWayLeavesNothingInAChosenFolder() throws Exception {
        var f = folders(false);
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        var out = f.resolve(SaveFolders.Kind.VIDEO, add(f, chosen));
        assertThrows(IOException.class, () -> out.write("video-1.mp4", p -> {
            Files.write(p, new byte[] {1, 2});
            throw new IOException("ffmpeg failed");
        }));
        assertFalse(Files.exists(chosen.resolve("video-1.mp4")), "its own half-written file removed");
    }

    @Test void aWriterThatFailsLeavesNoEmptyFile() throws Exception {
        var out = folders(false).resolve(SaveFolders.Kind.VIDEO, null);
        assertThrows(IllegalStateException.class, () -> out.write("video-1.mp4", p -> { throw new IllegalStateException("ffmpeg failed"); }));
        assertFalse(Files.exists(out.path().resolve("video-1.mp4")));
    }

    /** FORNAX_STUDIO_STATE: settings (places included) in the state folder, outputs in the home's. */
    @Test void stateIsKeptApartFromTheOutputsWhenSet() throws Exception {
        var err = new PrintStream(new ByteArrayOutputStream());
        Path home = dir.resolve("h"), state = dir.resolve("s");
        var apart = StudioServer.locations(home.toString(), state.toString(), dir.resolve("user"), err);
        assertEquals(state.resolve(MemorySetting.FILE), apart.settings());
        assertEquals(home.resolve("outputs"), apart.outputs());
        assertTrue(apart.homeSet());
        var f = new SaveFolders(apart.settings(), apart.outputs(), false, Map.of());
        add(f, Files.createDirectories(dir.resolve("chosen")));
        assertTrue(Files.exists(state.resolve(MemorySetting.FILE)));
        assertFalse(Files.exists(home.resolve(MemorySetting.FILE)));

        var together = StudioServer.locations(home.toString(), "", dir.resolve("user"), err);
        assertEquals(home.resolve(MemorySetting.FILE), together.settings(), "unset: the home, as before");

        var hosted = StudioServer.locations("", state.toString(), dir.resolve("user"), err);
        assertFalse(hosted.homeSet(), "a host passing only its state leaves the person's folders free to choose");
        assertEquals(dir.resolve("user/.fornax-studio/outputs"), hosted.outputs());
        assertEquals(state, hosted.state());

        var relative = assertThrows(IllegalArgumentException.class, () -> StudioServer.locations("", "rel/state", dir, err));
        assertEquals("FORNAX_STUDIO_STATE is \"rel/state\", not a folder's full path", relative.getMessage());
    }
}
