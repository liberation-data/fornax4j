package org.fornax4j.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Settings → Files' routes and saveTo on the generation routes (fornax-studio#321), over HTTP, with stub engines: a
 * temp home, state and person's folders, never the real ones.
 */
class SaveFoldersRoutesTest {
    @TempDir Path dir;
    private Studio studio;
    private StudioServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    private static final String IMAGE = "{\"model\": \"image:flux2-klein\", \"prompt\": \"a cat\", \"steps\": 1, \"width\": 256, \"height\": 256";

    @BeforeEach void start() throws Exception {
        Path cache = dir.resolve("hub");
        put(cache, "black-forest-labs/FLUX.2-klein-base-4b-fp8", "flux-2-klein-base-4b-fp8.safetensors");
        put(cache, "Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors");
        put(cache, "Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors");
        for (String f : List.of("Qwen3-Embedding-0.6B-Q8_0.gguf", "acestep-v15-turbo-Q8_0.gguf", "vae-BF16.gguf"))
            put(cache, "Serveurperso/ACE-Step-1.5-GGUF", f);
        for (String f : List.of("diffusion_models/ltx-2.5-22b-distilled-transformer-comfy-int8-convrot.safetensors",
                "text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors", "vae/ltx-2.5-video-vae-conv-bf16.safetensors",
                "vae/ltx-2.5-audio-vae-bf16.safetensors", "latent_upscale_models/ltx-2.5-latent-spatial-upscaler-x2-bf16-1.0.safetensors"))
            put(cache, "Lightricks/LTX-2.5", f);
        studio = new Studio(new Catalog(cache), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("home/outputs"));
        server = new StudioServer(studio, 0);
        server.folders = new SaveFolders(dir.resolve("state").resolve(MemorySetting.FILE), studio.outputs(), false,
                UserFolders.of(UserFolders.Os.XDG, k -> null, dir.resolve("person")));
        server.start();
    }

    @AfterEach void stop() {
        server.stop();
        studio.close();
    }

    private static void put(Path cache, String repo, String file) throws Exception { ModelFiles.put(cache, repo, file, new byte[100]); }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(20));
        b = body == null ? b.method(method, HttpRequest.BodyPublishers.noBody()) : b.method(method, HttpRequest.BodyPublishers.ofString(body));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, Object> event(String stream, String name) {
        Map<String, Object> found = null;
        for (String block : stream.split("\n\n"))
            if (block.startsWith("event: " + name + "\n")) found = Json.object(block.substring(block.indexOf("data: ") + 6));
        assertNotNull(found, "no " + name + " event in:\n" + stream);
        return found;
    }

    private String addPlace(Path folder) throws Exception {
        var r = call("POST", "/api/settings/files", Json.write(Json.obj("add", folder.toString())));
        assertEquals(200, r.statusCode(), r.body());
        return (String) Json.object(r.body()).get("added");
    }

    private static long count(Path folder) throws Exception {
        try (Stream<Path> s = Files.list(folder)) { return s.count(); }
    }

    @Test void anImageGoesToThePlaceSaveToNamesAndIsServed() throws Exception {
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        String place = addPlace(chosen);
        var done = event(call("POST", "/api/image", IMAGE + ", \"saveTo\": \"" + place + "\"}").body(), "done");
        Path file = Path.of((String) done.get("file"));
        assertEquals(chosen.toRealPath(), file.getParent());
        assertTrue(Files.size(file) > 0);
        assertEquals(0, count(studio.outputs()), "nothing in the outputs");
        var png = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + done.get("url"))).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, png.statusCode());
        assertEquals((byte) 0x89, png.body()[0]);

        Files.writeString(chosen.resolve("image-not-studios.png"), "x");
        assertEquals(404, call("GET", "/api/outputs/image-not-studios.png", null).statusCode(),
                "only what this backend wrote is served from a place");
    }

    /** A file Studio wrote to a place, replaced there since (by another file, or a link to one), is no longer served. */
    @Test void aReplacedFileInAPlaceIsNotServed() throws Exception {
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        String place = addPlace(chosen);
        Path secret = Files.writeString(dir.resolve("secret.txt"), "not Studio's");
        for (boolean link : new boolean[] {false, true}) {
            var done = event(call("POST", "/api/image", IMAGE + ", \"saveTo\": \"" + place + "\"}").body(), "done");
            Path file = Path.of((String) done.get("file"));
            assertEquals(200, call("GET", (String) done.get("url"), null).statusCode());
            Files.delete(file);
            if (link) {
                try { Files.createSymbolicLink(file, secret); }
                catch (UnsupportedOperationException | java.io.IOException e) { continue; }
            } else Files.writeString(file, "not Studio's");
            assertEquals(404, call("GET", (String) done.get("url"), null).statusCode(), link ? "a link" : "another file");
        }
    }

    /** An image written to a folder Studio made stays 0600: its writer doesn't make the file again with the umask. */
    @Test void anImageInTheOutputsIsPrivate() throws Exception {
        var done = event(call("POST", "/api/image", IMAGE + "}").body(), "done");
        Path file = Path.of((String) done.get("file"));
        if (SaveFolders.posix(file))
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    /**
     * A video for a place is encoded apart from it: its frames and sound never appear in the person's folder, nor are
     * left there when ffmpeg fails.
     */
    @Test void aVideoLeavesNoFramesInAPlace() throws Exception {
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        String place = addPlace(chosen);
        Path fake = dir.resolve("fake-ffmpeg");
        Files.writeString(fake, "#!/bin/sh\nexit 1\n");
        assertTrue(fake.toFile().setExecutable(true));
        var failing = new StudioServer(studio, 0, fake.toString());
        failing.folders = server.folders;
        failing.start();
        try {
            var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + failing.port() + "/api/video"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\","
                            + "\"width\": 160, \"height\": 128, \"frames\": 9, \"fps\": 8, \"steps\": 1, \"twoStage\": false,"
                            + "\"saveTo\": \"" + place + "\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(r.body().contains("event: error"), r.body());
            assertEquals(0, count(chosen), "nothing left in the place");
        } finally {
            failing.stop();
        }
    }

    /**
     * A video made here goes to the place saveTo names, the mp4 alone there and served, and one in the outputs stays
     * 0600 though ffmpeg writes it; with an ffmpeg that writes its last argument, so no real one is needed.
     */
    @Test void aVideoMadeHereGoesToThePlaceAloneAndInTheOutputsStaysPrivate() throws Exception {
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        String place = addPlace(chosen);
        Path fake = dir.resolve("fake-ffmpeg");
        Files.writeString(fake, "#!/bin/sh\nfor a; do last=$a; done\nprintf mp4 > \"$last\"\n");
        assertTrue(fake.toFile().setExecutable(true));
        var working = new StudioServer(studio, 0, fake.toString());
        working.folders = server.folders;
        working.start();
        try {
            for (String saveTo : new String[] {place, null}) {
                var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + working.port() + "/api/video"))
                        .POST(HttpRequest.BodyPublishers.ofString("{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\","
                                + "\"width\": 160, \"height\": 128, \"frames\": 9, \"fps\": 8, \"steps\": 1, \"twoStage\": false"
                                + (saveTo == null ? "" : ", \"saveTo\": \"" + saveTo + "\"") + "}")).build(), HttpResponse.BodyHandlers.ofString());
                Path file = Path.of((String) event(r.body(), "done").get("file"));
                assertEquals(saveTo == null ? studio.outputs() : chosen.toRealPath(), file.getParent(), r.body());
                assertEquals("mp4", Files.readString(file));
                assertEquals(1, count(file.getParent()), "the mp4 alone, its frames gone: " + file.getParent());
                var served = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + working.port()
                        + event(r.body(), "done").get("url"))).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, served.statusCode());
                assertEquals("mp4", served.body());
                if (saveTo == null && SaveFolders.posix(file))
                    assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
            }
        } finally {
            working.stop();
        }
    }

    /**
     * With no ffmpeg, a video for a place is refused before any work: its frames can't be kept in the person's folder,
     * as they are in the outputs, so a clip made would be lost when its mp4 can't be.
     */
    @Test void aVideoForAPlaceWithNoFfmpegIsRefusedBeforeAnyWork() throws Exception {
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        String place = addPlace(chosen);
        var none = new StudioServer(studio, 0, null);
        none.folders = server.folders;
        none.start();
        try {
            var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + none.port() + "/api/video"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"x\","
                            + "\"width\": 160, \"height\": 128, \"frames\": 9, \"fps\": 8, \"steps\": 1, \"twoStage\": false,"
                            + "\"saveTo\": \"" + place + "\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(409, r.statusCode(), r.body());
            var body = Json.object(r.body());
            assertEquals(SaveFolders.Refused.NEEDS_FFMPEG, body.get("code"));
            assertEquals(place, body.get("place"));
            assertTrue(((String) body.get("error")).contains("FORNAX_STUDIO_FFMPEG"), body.toString());
            assertEquals(0, count(chosen), "nothing in the place");
            assertEquals(0, count(studio.outputs()), "nothing written elsewhere instead");
            for (Object m : Json.list(Json.object(call("GET", "/api/models", null).body()), "models"))
                assertEquals(false, ((Map<?, ?>) m).get("loaded"), "no model loaded for it: " + m);
        } finally {
            none.stop();
        }
    }

    @Test void settingsChooseTheKindsFolderAndNoSaveToKeepsTheOutputs() throws Exception {
        var none = event(call("POST", "/api/image", IMAGE + "}").body(), "done");
        assertEquals(studio.outputs(), Path.of((String) none.get("file")).getParent(), "the default, as before the migration");

        Path music = Files.createDirectories(dir.resolve("music"));
        String place = addPlace(music);
        var set = call("POST", "/api/settings/files", Json.write(Json.obj("kind", "song", "place", place)));
        assertEquals(place, Json.get(Json.object(set.body()), "kinds", "song", "place"));
        var song = event(call("POST", "/api/song", "{\"model\": \"song:acestep-turbo\", \"caption\": \"country\", \"duration\": 1}").body(), "done");
        assertEquals(music.toRealPath(), Path.of((String) song.get("file")).getParent());
        try (Stream<Path> s = Files.list(music)) {
            assertTrue(s.allMatch(p -> p.getFileName().toString().startsWith("song-")), "the song and its companions");
        }

        var status = Json.object(call("GET", "/api/settings/files", null).body());
        assertEquals(false, status.get("homeSet"));
        assertEquals(music.toRealPath().toString(), Json.get(status, "kinds", "song", "folder"));
        assertEquals(dir.resolve("person/Music/Fornax4j").toString(), Json.get(status, "kinds", "song", "osDefault"));
    }

    @Test void aGoneFolderIsRefusedBeforeAnyWork() throws Exception {
        Path chosen = Files.createDirectories(dir.resolve("chosen"));
        String place = addPlace(chosen);
        Files.delete(chosen);
        for (String[] r : List.of(new String[] {"/api/image", IMAGE + ", \"saveTo\": \"" + place + "\"}"},
                new String[] {"/api/song", "{\"model\": \"song:acestep-turbo\", \"caption\": \"c\", \"saveTo\": \"" + place + "\"}"},
                new String[] {"/api/video", "{\"model\": \"video:ltx-2.5-distilled\", \"prompt\": \"p\", \"saveTo\": \"" + place + "\"}"})) {
            var refused = call("POST", r[0], r[1]);
            assertEquals(409, refused.statusCode(), r[0] + ": " + refused.body());
            var body = Json.object(refused.body());
            assertEquals(SaveFolders.Refused.UNUSABLE, body.get("code"));
            assertEquals(place, body.get("place"));
            assertTrue(((String) body.get("error")).contains("Put it back, or choose another folder in Save to"), body.toString());
        }
        assertFalse(Files.exists(chosen), "not made again");
        assertEquals(0, count(studio.outputs()), "nothing written elsewhere instead");
        for (Object m : Json.list(Json.object(call("GET", "/api/models", null).body()), "models"))
            assertEquals(false, ((Map<?, ?>) m).get("loaded"), "no model loaded for it: " + m);
        assertEquals(400, call("POST", "/api/image", IMAGE + ", \"saveTo\": 3}").statusCode());
    }

    @Test void placesAreCheckedWhenAdded() throws Exception {
        var relative = call("POST", "/api/settings/files", "{\"add\": \"Pictures\"}");
        assertEquals(400, relative.statusCode());
        assertEquals("a folder is given by its full path, not Pictures", Json.object(relative.body()).get("error"));
        Path file = Files.writeString(dir.resolve("file.txt"), "x");
        assertEquals(400, call("POST", "/api/settings/files", Json.write(Json.obj("add", file.toString()))).statusCode());
    }

    @Test void aHomeSetRefusesChoosingAFolder() throws Exception {
        server.folders = new SaveFolders(dir.resolve("state").resolve(MemorySetting.FILE), studio.outputs(), true, Map.of());
        var r = call("POST", "/api/settings/files", Json.write(Json.obj("add", dir.toString())));
        assertEquals(409, r.statusCode());
        assertEquals(SaveFolders.Refused.HOME_SET, Json.object(r.body()).get("code"));
        var done = event(call("POST", "/api/image", IMAGE + ", \"saveTo\": \"anything\"}").body(), "done");
        assertEquals(studio.outputs(), Path.of((String) done.get("file")).getParent(), "everything in <home>/outputs, as before");
    }
}
