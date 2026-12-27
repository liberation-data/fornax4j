package org.fornax4j.studio;

import org.fornax4j.api.internal.Requests;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.sd.PromptUpsampler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An image drawn here from a prompt the model's prompt upsampler rewrote (fornax-studio#226): the preset's
 * {@code upsampler} default, {@code upsample}'s refusals before the stream, and the stream with the upsampler loaded by
 * a test's loader, which records what it was asked and when. Image models are stubbed: nothing runs on the GPU.
 */
class UpsampleTest {
    static final String FLUX3 = "image:flux3-klein", FLUX2 = "image:flux2-klein";

    @TempDir Path dir;
    private Path cache;
    private Studio studio;
    private StudioServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    /** What the test's upsampler answers, as the engine's response JSON. */
    private volatile String answer = answer("a red fox in tall grass at dawn, soft light, 35mm photograph");
    private volatile long bytes = 1000;
    private final AtomicInteger loads = new AtomicInteger(), closes = new AtomicInteger();
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private final List<Integer> images = new CopyOnWriteArrayList<>();
    /** Whether the image model was loaded when the upsampler loaded, and when it closed: never, as it is freed first. */
    private final List<Boolean> imageLoaded = new CopyOnWriteArrayList<>();

    /** What the test's loader does first, as it sizes and as it loads: nothing, unless a test breaks something there. */
    private volatile Runnable sizing = () -> {}, loading = () -> {};
    /** What the upsampler waits for before it answers: nothing, unless a test holds it there. */
    private volatile CountDownLatch answering = new CountDownLatch(0);
    /** Upsamplers loaded now, and the most there have been at once. */
    private final AtomicInteger live = new AtomicInteger(), mostLive = new AtomicInteger();
    /** What requests held of the pool's budget as each upsampler loaded. */
    private final List<Long> heldAtLoad = new CopyOnWriteArrayList<>();

    private final PromptUpsampler.Loader loader = new PromptUpsampler.Loader() {
        @Override public PromptUpsampler.Model load(Path gguf, Path mmproj) {
            loading.run();
            loads.incrementAndGet();
            heldAtLoad.add(studio.workingBytes());
            mostLive.accumulateAndGet(live.incrementAndGet(), Math::max);
            imageLoaded.add(studio.isLoaded(FLUX3));
            return new PromptUpsampler.Model() {
                @Override public String chatJson(String requestJson, List<BufferedImage> refs) {
                    asked.add(requestJson);
                    images.add(refs.size());
                    try {
                        answering.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return answer;
                }

                @Override public void close() {
                    live.decrementAndGet();
                    closes.incrementAndGet();
                    imageLoaded.add(studio.isLoaded(FLUX3));
                }
            };
        }

        @Override public long bytes(Path gguf, Path mmproj) {
            sizing.run();
            return bytes;
        }
    };

    @BeforeEach void start() throws Exception {
        cache = dir.resolve("hub");
        put("leejet/flux-3-image-klein-GGUF", "flux3-image-klein-Q8_0.gguf");
        put("Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors");
        put("Qwen/Qwen3-VL-4B-Instruct-GGUF", "Qwen3VL-4B-Instruct-Q4_K_M.gguf");
        put("black-forest-labs/FLUX.2-klein-base-4b-fp8", "flux-2-klein-base-4b-fp8.safetensors");
        put("Comfy-Org/z_image_turbo", "split_files/text_encoders/qwen_3_4b.safetensors");
        studio = new Studio(new Catalog(cache), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("outputs"),
                (gguf, tokens) -> 0L, gguf -> Set.of(), loader);
        server = new StudioServer(studio, 0);
        server.start();
    }

    @AfterEach void stop() {
        server.stop();
        studio.close();
    }

    private void put(String repo, String file) throws Exception { ModelFiles.put(cache, repo, file, new byte[100]); }

    private static String answer(String caption) { return Json.write(Json.obj("message", Json.obj("content", caption))); }

    /** FLUX 3 Image Klein's upsampler group, by the catalogue. */
    private static ModelSet.OptionalGroup group() {
        return ModelCatalog.require("flux3-klein").optionalGroup(ModelCatalog.UPSAMPLER).orElseThrow();
    }

    /** The upsampler's files on disk, as fornax pull --with pup leaves them: its system prompts the model's own shape. */
    private long putUpsampler() throws Exception {
        long total = 0;
        for (var part : group().parts()) {
            byte[] content = part.role().equals(ModelCatalog.UPSAMPLER_PROMPTS)
                    ? Json.write(Json.obj(PromptUpsampler.DRAW, "SYSTEM-DRAW", PromptUpsampler.EDIT, "SYSTEM-EDIT")).getBytes(StandardCharsets.UTF_8)
                    : new byte[100];
            ModelFiles.put(cache, part.primary().repo(), part.primary().file(), content);
            total += content.length;
        }
        return total;
    }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(Duration.ofSeconds(20));
        b = body == null ? b.method(method, HttpRequest.BodyPublishers.noBody()) : b.method(method, HttpRequest.BodyPublishers.ofString(body));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> draw(String model, Object upsample, Object... more) throws Exception {
        var body = Json.obj("model", model, "prompt", "a fox", "steps", 1, "width", 256, "height", 256);
        if (upsample != null) body.put("upsample", upsample);
        for (int i = 0; i + 1 < more.length; i += 2) body.put((String) more[i], more[i + 1]);
        return call("POST", "/api/image", Json.write(body));
    }

    private static List<Map<String, Object>> events(String stream, String name) {
        List<Map<String, Object>> found = new ArrayList<>();
        for (String block : stream.split("\n\n"))
            if (block.startsWith("event: " + name + "\n")) found.add(Json.object(block.substring(block.indexOf("data: ") + 6)));
        return found;
    }

    private static Map<String, Object> event(String stream, String name) {
        var all = events(stream, name);
        assertFalse(all.isEmpty(), "no " + name + " event in:\n" + stream);
        return all.getLast();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> defaults(String id) throws Exception {
        return Json.list(Json.object(call("GET", "/api/models", null).body()), "models").stream()
                .map(m -> (Map<String, Object>) m).filter(m -> m.get("id").equals(id)).findFirst()
                .map(m -> (Map<String, Object>) m.get("defaults")).orElseThrow();
    }

    private static String png() throws Exception {
        var out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), "png", out);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
    }

    // ---- the preset's default ----

    /**
     * A preset whose set has an upsampler says whether it is on disk, what it takes there once it is, and what pulls
     * it (the pull route's body, and the command); a preset whose set has none has no such default.
     */
    @Test void aPresetWhoseSetHasAnUpsamplerSaysWhetherItIsOnDiskAndHowToPullIt() throws Exception {
        @SuppressWarnings("unchecked") var missing = (Map<String, Object>) defaults(FLUX3).get("upsampler");
        assertNotNull(missing);
        assertEquals(false, missing.get("onDisk"));
        assertTrue(missing.containsKey("sizeBytes") && missing.get("sizeBytes") == null, "not known from the disk: " + missing);
        assertEquals(Json.obj("id", "flux3-klein", "with", List.of("pup")), missing.get("pull"));
        assertEquals("fornax pull flux3-klein --with pup", missing.get("command"));
        assertEquals("FLUX 3 Image Klein prompt upsampler", missing.get("title"));
        assertTrue(String.valueOf(missing.get("license")).startsWith("Apache-2.0"), "the group's own licence, said before it downloads");
        assertFalse(defaults(FLUX2).containsKey("upsampler"), "flux2-klein has none");
        assertEquals(16L, defaults(FLUX3).get("steps"), "the preset's own defaults stay");

        long total = putUpsampler();
        @SuppressWarnings("unchecked") var there = (Map<String, Object>) defaults(FLUX3).get("upsampler");
        assertEquals(true, there.get("onDisk"));
        assertEquals(total, ((Number) there.get("sizeBytes")).longValue());
    }

    // ---- refusals before the stream ----

    /** Without upsample, or with false, an image is drawn as before: no upsampling, revisedPrompt null. */
    @Test void withoutUpsampleNothingChanges() throws Exception {
        putUpsampler();
        for (Object upsample : new Object[] {null, false}) {
            var r = draw(FLUX3, upsample);
            assertEquals(200, r.statusCode(), r.body());
            var done = event(r.body(), "done");
            assertTrue(done.containsKey("revisedPrompt") && done.get("revisedPrompt") == null, done.toString());
            assertTrue(events(r.body(), "status").stream().noneMatch(s -> "upsampling".equals(s.get("state"))), r.body());
        }
        assertEquals(0, loads.get(), "the upsampler isn't loaded");
    }

    @Test void anUpsampleThatIsntABooleanIsA400() throws Exception {
        for (Object bad : List.of("true", 1, List.of(true))) {
            var r = draw(FLUX3, bad);
            assertEquals(400, r.statusCode(), bad + ": " + r.body());
            assertEquals("upsample is a boolean: true or false", Json.object(r.body()).get("error"));
        }
    }

    /** A model whose set has no upsampler is a 400 naming those that have one, before anything loads. */
    @Test void aModelWithoutAnUpsamplerIsA400BeforeTheStream() throws Exception {
        var r = draw(FLUX2, true);
        assertEquals(400, r.statusCode(), r.body());
        assertEquals("upsample: flux2-klein has no prompt upsampler; flux3-klein has one", Json.object(r.body()).get("error"));
        assertEquals(0, loads.get());
        assertFalse(studio.isLoaded(FLUX2));
    }

    /** One whose upsampler isn't on disk is a 404 saying how to pull it, and nothing is downloaded or loaded. */
    @Test void anUpsamplerNotOnDiskIsA404WithThePull() throws Exception {
        var r = draw(FLUX3, true);
        assertEquals(404, r.statusCode(), r.body());
        var body = Json.object(r.body());
        assertEquals("model_not_found", body.get("code"));
        assertEquals("upsample", body.get("field"));
        assertEquals("flux3-klein's prompt upsampler is not downloaded: pull it with fornax pull flux3-klein --with pup, "
                + "or draw without upsample", body.get("error"));
        assertEquals(0, loads.get());
        assertFalse(studio.isLoaded(FLUX3));
    }

    // ---- the stream ----

    /**
     * The upsampler is loaded, asked as Black Forest Labs' code asks it, and freed before the image model loads; done
     * gives its caption as it gave it.
     */
    @Test void anUpsampledImageIsDrawnFromTheCaption() throws Exception {
        putUpsampler();
        var r = draw(FLUX3, true);
        assertEquals(200, r.statusCode(), r.body());
        var statuses = events(r.body(), "status");
        assertEquals(Json.obj("state", "upsampling", "model", FLUX3, "sizeBytes", 1000L, "ranOn", Placement.THIS_COMPUTER),
                statuses.getFirst(), "first, before the image model loads");
        assertEquals("loading", statuses.get(1).get("state"), r.body());
        var done = event(r.body(), "done");
        assertEquals("a red fox in tall grass at dawn, soft light, 35mm photograph", done.get("revisedPrompt"));
        assertEquals(1, loads.get());
        assertEquals(1, closes.get(), "freed");
        assertEquals(List.of(false, false), imageLoaded, "loaded and freed while the image model wasn't loaded");
        assertEquals(List.of(1000L), heldAtLoad, "its memory held from the budget while it ran");
        assertEquals(0, studio.workingBytes(), "and given back");
        assertTrue(asked.getFirst().contains("SYSTEM-DRAW") && asked.getFirst().contains("\"a fox\""), asked.getFirst());
        assertEquals(List.of(0), images);
        assertTrue(studio.isLoaded(FLUX3), "then the image model drew");
    }

    /** An edit's references go to the upsampler with the request, as an edit is asked. */
    @Test void anEditsReferencesAreUpsampledWithIt() throws Exception {
        putUpsampler();
        var r = draw(FLUX3, true, "image", List.of(png()));
        assertEquals(200, r.statusCode(), r.body());
        assertNotNull(event(r.body(), "done").get("revisedPrompt"));
        assertTrue(asked.getFirst().contains("SYSTEM-EDIT") && asked.getFirst().contains("User request: a fox"), asked.getFirst());
        assertEquals(List.of(1), images);
    }

    /** A caption the model left empty, or one too long to draw, is the stream's error, and the image model isn't loaded. */
    @Test void anEmptyOrTooLongCaptionIsTheStreamsError() throws Exception {
        putUpsampler();
        answer = answer("   ");
        var empty = event(draw(FLUX3, true).body(), "error");
        assertEquals("the prompt upsampler gave no prompt", empty.get("message"));
        answer = answer("x".repeat(Requests.MAX_IMAGE_PROMPT + 1));
        var tooLong = event(draw(FLUX3, true).body(), "error");
        assertTrue(String.valueOf(tooLong.get("message")).contains("more than the " + Requests.MAX_IMAGE_PROMPT), tooLong.toString());
        assertEquals(2, closes.get(), "freed each time");
        assertEquals(List.of(1000L, 1000L), heldAtLoad);
        assertEquals(0, studio.workingBytes(), "its hold given back each time");
        assertFalse(studio.isLoaded(FLUX3));
    }

    /** An upsampler that fails to load, its native library's LinkageError too, is the stream's error in its words. */
    @Test void anUpsamplerThatFailsToLoadIsTheStreamsError() throws Exception {
        putUpsampler();
        for (Runnable broken : List.<Runnable>of(() -> { throw new IllegalStateException("BROKEN-LOAD"); },
                () -> { throw new UnsatisfiedLinkError("BROKEN-LOAD"); })) {
            loading = broken;
            var r = draw(FLUX3, true);
            assertEquals("BROKEN-LOAD", event(r.body(), "error").get("message"), r.body());
            assertTrue(events(r.body(), "done").isEmpty(), r.body());
            assertEquals(0, studio.workingBytes(), "the hold given back: " + broken);
        }
        assertFalse(studio.isLoaded(FLUX3));
    }

    /** Its system prompts file gone once the request was accepted is the stream's error, naming the file. */
    @Test void aSystemPromptsFileThatCantBeReadIsTheStreamsError() throws Exception {
        putUpsampler();
        var prompts = group().parts().stream().filter(p -> p.role().equals(ModelCatalog.UPSAMPLER_PROMPTS)).findFirst()
                .orElseThrow().primary().file();
        sizing = () -> {   // asked after the files are found, before the prompts are read
            try (var files = Files.walk(cache)) {
                for (Path p : files.filter(p -> p.getFileName().toString().equals(prompts)).toList()) Files.delete(p);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        var r = draw(FLUX3, true);
        assertTrue(String.valueOf(event(r.body(), "error").get("message")).contains(prompts), r.body());
        assertEquals(0, studio.workingBytes(), "the hold given back");
        assertEquals(0, loads.get());
        assertFalse(studio.isLoaded(FLUX3));
    }

    /** Its memory is held from the pool's budget: one that can't have it is the stream's error, nothing loaded. */
    @Test void anUpsamplerThePoolHasNoRoomForIsTheStreamsError() throws Exception {
        putUpsampler();
        bytes = 1L << 50;   // past the budget and any machine's memory: the pool goes past its budget while the machine keeps its floor
        var r = draw(FLUX3, true);
        var error = event(r.body(), "error");
        assertTrue(String.valueOf(error.get("message")).contains("upsampling its prompt"), error.toString());
        assertEquals(0, loads.get());
        assertEquals(0, studio.workingBytes());
        assertFalse(studio.isLoaded(FLUX3));
        bytes = 1000;
        assertNotNull(event(draw(FLUX3, true).body(), "done").get("revisedPrompt"), "the turn given back: the next one runs");
    }

    /**
     * The image model already loaded when the upsampler's memory can't be had beside it stays loaded: the hold is
     * refused, nothing unloaded for it, and nothing kept of the budget. (Studio pins no model here, so a loaded one is
     * the case there is.)
     */
    @Test void aLoadedImageModelStaysLoadedWhenTheUpsamplerCantFitBesideIt() throws Exception {
        putUpsampler();
        assertEquals(200, draw(FLUX3, false).statusCode());
        assertTrue(studio.isLoaded(FLUX3));
        bytes = 1L << 50;
        var error = event(draw(FLUX3, true).body(), "error");
        assertTrue(String.valueOf(error.get("message")).contains("upsampling its prompt"), error.toString());
        assertTrue(studio.isLoaded(FLUX3), "not unloaded for a hold that can't fit");
        assertEquals(0, loads.get());
        assertEquals(0, studio.workingBytes());
    }

    // ---- one at a time, and a page that leaves ----

    /** A request's stream as it comes, its lines read until one contains {@code until}. */
    private BufferedReader streaming(Object... body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/image"))
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(Json.obj(body)))).build();
        return new BufferedReader(new InputStreamReader(client.send(req, HttpResponse.BodyHandlers.ofInputStream()).body(),
                StandardCharsets.UTF_8));
    }

    private static String readUntil(BufferedReader in, String until) throws IOException {
        var seen = new StringBuilder();
        for (String line; (line = in.readLine()) != null; ) {
            seen.append(line).append('\n');
            if (line.contains(until)) return seen.toString();
        }
        throw new AssertionError("no " + until + " in:\n" + seen);
    }

    /**
     * Two requests that upsample at once take turns: the second waits for the first's upsampler to be freed, so one
     * is loaded at a time, though the budget has room for both; then each draws from its own caption.
     */
    @Test void twoUpsamplesTakeTurns() throws Exception {
        putUpsampler();
        answering = new CountDownLatch(1);
        Object[] body = {"model", FLUX3, "prompt", "a fox", "steps", 1, "width", 256, "height", 256, "upsample", true};
        try (var first = streaming(body); var second = streaming(body)) {
            readUntil(first, "upsampling");
            readUntil(second, "upsampling");
            long until = System.nanoTime() + 2_000_000_000L;
            while (loads.get() < 1 && System.nanoTime() < until) Thread.sleep(10);
            Thread.sleep(300);   // time for a second load, were it not waiting its turn
            assertEquals(1, loads.get(), "the second waits for the first");
            assertEquals(1000, studio.workingBytes(), "and holds nothing of the budget while it waits");
            answering.countDown();
            assertTrue(readUntil(first, "event: done").contains("event: done"));
            assertTrue(readUntil(second, "event: done").contains("event: done"));
        }
        assertEquals(2, loads.get());
        assertEquals(1, mostLive.get(), "one upsampler loaded at a time");
        assertEquals(0, studio.workingBytes());
    }

    /** The body of an image request, its stream read until {@code until} and then the connection closed. */
    private void leaveAfter(String until, Object... body) throws Exception {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            s.setSoTimeout(5000);
            byte[] b = Json.write(Json.obj(body)).getBytes(StandardCharsets.UTF_8);
            OutputStream out = s.getOutputStream();
            out.write(("POST /api/image HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + b.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(b);
            out.flush();
            readUntil(new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8)), until);
        }
    }

    /** Waits up to five seconds for {@code done}, true once it is. */
    private static boolean eventually(BooleanSupplier done) throws InterruptedException {
        long until = System.nanoTime() + 5_000_000_000L;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > until) return false;
            Thread.sleep(5);
        }
        return true;
    }

    /** That a page's closed connection can be seen with nothing written ({@link org.fornax4j.http.ClientWatch}). */
    private static void assumeTheWatchSees() {
        String os = System.getProperty("os.name", "");
        assumeTrue(os.equals("Linux") || os.startsWith("Mac"), "a closed connection is seen on Linux and macOS only");
        assertTrue(Sse.keepAliveMillis >= 15_000, "no keep-alive meanwhile: the watch alone sees the page go");
    }

    /**
     * A page that leaves while its prompt is upsampled doesn't have the image model loaded for it: the upsample, which
     * can't be stopped, answers, is freed, and the request ends there. Its going is seen with nothing written (no
     * keep-alive is due), as the connection's close.
     */
    @Test void aPageThatLeavesWhileUpsamplingLoadsNoImageModel() throws Exception {
        assumeTheWatchSees();
        putUpsampler();
        answering = new CountDownLatch(1);
        leaveAfter("upsampling", "model", FLUX3, "prompt", "a fox", "steps", 1, "width", 256, "height", 256, "upsample", true);
        assertTrue(eventually(() -> loads.get() == 1));
        Thread.sleep(1000);   // ten of the watch's looks at the closed connection
        answering.countDown();
        assertTrue(eventually(() -> closes.get() == 1), "the upsampler freed");
        Thread.sleep(500);   // time for the image model to load, were it to
        assertFalse(studio.isLoaded(FLUX3), "the image model never loaded for a page that has gone");
        assertEquals(0, studio.workingBytes());
    }

    /**
     * A page that leaves while it waits its turn gives the turn up when it next asks, within a second: its upsampler
     * never loads, and the turn's holder is not waited for.
     */
    @Test void aPageThatLeavesWhileWaitingItsTurnGivesItUp() throws Exception {
        assumeTheWatchSees();
        putUpsampler();
        answering = new CountDownLatch(1);
        Object[] body = {"model", FLUX3, "prompt", "a fox", "steps", 1, "width", 256, "height", 256, "upsample", true};
        try (var first = streaming(body)) {
            readUntil(first, "upsampling");
            assertTrue(eventually(() -> loads.get() == 1));
            leaveAfter("upsampling", body);
            assertTrue(eventually(() -> studio.upsamplesWaiting() == 1), "the second waits its turn");
            assertTrue(eventually(() -> studio.upsamplesWaiting() == 0), "and gives it up, the first still upsampling");
            assertEquals(1, live.get());
            answering.countDown();
            readUntil(first, "event: done");
        }
        assertEquals(1, loads.get(), "the second, gone, never loaded the upsampler");
        assertEquals(0, studio.workingBytes());
    }

    /** A request waiting for its turn ({@link Studio#upsampling}) on another thread, and what became of it. */
    private record Waiter(Thread thread, CompletableFuture<Object> outcome) {}

    /** A request that waits its turn as the {@code queued}th waiter, and on it adds its name to {@code served}. */
    @SuppressWarnings("try")   // the turn is held for the block, not used in it
    private Waiter waiting(String name, BooleanSupplier wanted, List<String> served, int queued) throws InterruptedException {
        var outcome = new CompletableFuture<Object>();
        var t = new Thread(() -> {
            try (var held = studio.upsampling(name, 1000, wanted)) {
                served.add(name);
                outcome.complete("ran");
            } catch (RuntimeException e) {
                outcome.complete(List.of(e, Thread.currentThread().isInterrupted()));
            }
        });
        t.start();
        assertTrue(eventually(() -> studio.upsamplesWaiting() == queued || outcome.isDone()), name + " queued");
        return new Waiter(t, outcome);
    }

    private Waiter waiting(BooleanSupplier wanted) throws InterruptedException {
        return waiting("second", wanted, new CopyOnWriteArrayList<>(), 1);
    }

    /** That the turn is free, one turn alone, and nothing of the budget held: the next runs, the one after waits. */
    @SuppressWarnings("try")   // the turn is held for the block, not used in it
    private void turnFree() {
        long until = System.nanoTime() + 2_000_000_000L;
        try (var next = studio.upsampling("next", 1000, () -> System.nanoTime() < until)) {
            long t0 = System.nanoTime();
            assertThrows(CancellationException.class, () -> studio.upsampling("after", 1000, () -> false));
            assertTrue(System.nanoTime() - t0 > 900_000_000L, "the one after waited: no second turn given back");
        }
        assertEquals(0, studio.workingBytes());
        assertEquals(0, studio.upsamplesWaiting(), "no ticket left behind");
    }

    /**
     * Requests waiting their turn are served in the order they asked, however often each asks meanwhile whether its
     * page is there: asking again doesn't cost a request its place.
     */
    @Test void waitingRequestsAreServedInTheOrderTheyAsked() throws Exception {
        long was = UpsampleTurns.pollMillis;
        UpsampleTurns.pollMillis = 2;   // each waiter asks many times while it waits
        try {
            var first = studio.upsampling("first", 1000, () -> true);
            List<String> served = new CopyOnWriteArrayList<>();
            var waiters = new ArrayList<Waiter>();
            for (String name : List.of("a", "b", "c", "d")) waiters.add(waiting(name, () -> true, served, waiters.size() + 1));
            Thread.sleep(100);   // some fifty asks each: not a race, as each keeps its place however many there are
            first.close();
            for (var w : waiters) assertEquals("ran", w.outcome().get(5, TimeUnit.SECONDS));
            assertEquals(List.of("a", "b", "c", "d"), served);
        } finally {
            UpsampleTurns.pollMillis = was;
        }
        turnFree();
    }

    /**
     * A turn that comes after its page left, before the request asked again, isn't run; a request whose page leaves
     * while it waits gives up its place, holding up nobody behind it; a wait that is interrupted gives up its place
     * with the interrupt kept; and a turn closed twice gives back once. None keeps the turn.
     */
    @Test void aTurnIsGivenUpByAPageGoneJustBeforeItComesOrByAnInterrupt() throws Exception {
        long was = UpsampleTurns.pollMillis;
        UpsampleTurns.pollMillis = TimeUnit.HOURS.toMillis(1);   // no ask while it waits: only the one on its turn
        try {
            var first = studio.upsampling("first", 1000, () -> true);
            var wanted = new AtomicBoolean(true);
            var asked = new AtomicInteger();
            var gone = waiting(() -> { asked.incrementAndGet(); return wanted.get(); });
            wanted.set(false);
            first.close();
            first.close();   // twice: given back once
            assertInstanceOf(CancellationException.class, ((List<?>) gone.outcome().get(5, TimeUnit.SECONDS)).get(0));
            assertEquals(1, asked.get(), "asked once, as its turn came");
        } finally {
            UpsampleTurns.pollMillis = was;
        }
        turnFree();

        UpsampleTurns.pollMillis = 2;
        try {
            var first = studio.upsampling("first", 1000, () -> true);
            var gone = waiting(() -> false);   // gone while it waits: it gives up as it asks, the first still upsampling
            assertInstanceOf(CancellationException.class, ((List<?>) gone.outcome().get(5, TimeUnit.SECONDS)).get(0));
            List<String> served = new CopyOnWriteArrayList<>();
            var behind = waiting("behind", () -> true, served, 1);
            first.close();
            assertEquals("ran", behind.outcome().get(5, TimeUnit.SECONDS), "not held up by the one that gave up");
        } finally {
            UpsampleTurns.pollMillis = was;
        }
        turnFree();

        var first = studio.upsampling("first", 1000, () -> true);
        var interrupted = waiting(() -> true);
        interrupted.thread().interrupt();
        var out = (List<?>) interrupted.outcome().get(5, TimeUnit.SECONDS);
        assertInstanceOf(CancellationException.class, out.get(0));
        assertEquals(true, out.get(1), "the interrupt kept");
        first.close();
        turnFree();
    }

    /**
     * A request whose check of its page fails, while it waits or as its turn comes, fails with that, and keeps neither
     * its place nor the turn.
     */
    @Test void aCheckThatFailsKeepsNeitherThePlaceNorTheTurn() throws Exception {
        long was = UpsampleTurns.pollMillis;
        UpsampleTurns.pollMillis = 2;
        try {
            var first = studio.upsampling("first", 1000, () -> true);
            var failing = waiting(() -> { throw new IllegalStateException("BROKEN-CHECK"); });
            var out = (List<?>) failing.outcome().get(5, TimeUnit.SECONDS);
            assertEquals("BROKEN-CHECK", ((RuntimeException) out.get(0)).getMessage());
            assertTrue(eventually(() -> studio.upsamplesWaiting() == 0), "its place given up while it waited");
            first.close();
        } finally {
            UpsampleTurns.pollMillis = was;
        }
        turnFree();

        UpsampleTurns.pollMillis = TimeUnit.HOURS.toMillis(1);   // no ask while it waits: only the one on its turn
        try {
            var first = studio.upsampling("first", 1000, () -> true);
            var broken = new AtomicBoolean();
            var failing = waiting(() -> { if (broken.get()) throw new IllegalStateException("BROKEN-CHECK"); return true; });
            broken.set(true);
            first.close();
            var out = (List<?>) failing.outcome().get(5, TimeUnit.SECONDS);
            assertEquals("BROKEN-CHECK", ((RuntimeException) out.get(0)).getMessage());
        } finally {
            UpsampleTurns.pollMillis = was;
        }
        turnFree();   // the turn it came to given back
    }

    /** Image models stubbed, the upsampler is a stub too: it loads nothing and marks its caption as a stub's. */
    @Test void aStubbedStudiosUpsamplerIsAStub() throws Exception {
        putUpsampler();
        try (var stubbed = new Studio(new Catalog(cache), 1L << 30, null, EnumSet.allOf(Catalog.Kind.class), dir.resolve("out2"))) {
            var s = new StudioServer(stubbed, 0);
            s.start();
            try {
                var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/api/image"))
                        .POST(HttpRequest.BodyPublishers.ofString(Json.write(Json.obj("model", FLUX3, "prompt", "a fox",
                                "steps", 1, "width", 256, "height", 256, "upsample", true)))).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals("(stub) a fox", event(r.body(), "done").get("revisedPrompt"), r.body());
                assertEquals(0L, events(r.body(), "status").getFirst().get("sizeBytes"), "a stub holds nothing");
                // an edit's user turn is in parts, the request in the last of them
                var edit = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/api/image"))
                        .POST(HttpRequest.BodyPublishers.ofString(Json.write(Json.obj("model", FLUX3, "prompt", "a fox",
                                "steps", 1, "image", List.of(png()), "upsample", true)))).build(), HttpResponse.BodyHandlers.ofString());
                var caption = String.valueOf(event(edit.body(), "done").get("revisedPrompt"));
                assertTrue(caption.startsWith("(stub) ") && caption.contains("User request: a fox"), edit.body());
            } finally {
                s.stop();
            }
        }
    }
}
