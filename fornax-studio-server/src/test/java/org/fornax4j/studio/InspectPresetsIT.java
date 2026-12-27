package org.fornax4j.studio;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Each of Studio's Inspect presets (invoice, defects, review) on its bundled sample, through POST /api/inspect with the
 * real model, as the window sends it: the reply must finish on its own (finish reason "stop", in well under its
 * maxTokens), and say one thing the sample shows. A preset that loops until the token cap passed every request-shape
 * test (fornax4j#832), so only a run on the model finds it. Each is skipped unless its model is in the Hugging Face
 * cache, and all of them without the native libraries; run them on the GPU machines with the release's suites:
 * {@code ./gradlew :fornax-studio-server:test --tests '*InspectPresetsIT'}.
 *
 * <p>The prompts, schemas and samples are fornax-studio's ({@code src/studio/inspectPresets.ts} and
 * {@code public/samples/}): keep them in step.
 */
class InspectPresetsIT {
    /** At most this share of a preset's maxTokens: a reply that stops near the cap is about to stop not stopping. */
    static final double MOST_OF_THE_CAP = 0.5;

    static Studio studio;
    static StudioServer server;
    final HttpClient client = HttpClient.newHttpClient();

    @BeforeAll
    static void start() throws Exception {
        String lib = System.getProperty("fornax.library.path");
        assumeTrue(lib != null && new File(lib, System.mapLibraryName("fornax_llama")).isFile(), "native library not built");
        studio = new Studio(new Catalog(), 12L << 30, null, EnumSet.noneOf(Catalog.Kind.class),
                Files.createTempDirectory("inspect-presets-it"));
        // here, whatever FORNAX_SERVER or FORNAX_STUDIO_SECRET the shell has: the run is this computer's model's
        server = new StudioServer(studio, 0, null, Pulls.standard(studio.catalog()), null, Placement.here());
        server.start();
    }

    @AfterAll
    static void stop() {
        if (server != null) server.stop();
        if (studio != null) studio.close();
    }

    @Test
    @Models("qwen3-vl-4b")
    void invoiceReadsTheTotal() throws Exception {
        String schema = """
                {"type": "object", "properties": {
                  "vendor": {"type": "string"}, "invoice_number": {"type": "string"},
                  "date": {"type": "string", "description": "YYYY-MM-DD"},
                  "line_items": {"type": "array", "items": {"type": "object", "properties": {
                    "description": {"type": "string"}, "quantity": {"type": "number"},
                    "unit_price": {"type": "number"}, "amount": {"type": "number"}},
                    "required": ["description", "quantity", "unit_price", "amount"]}},
                  "subtotal": {"type": "number"}, "tax": {"type": "number"}, "total": {"type": "number"}},
                 "required": ["vendor", "invoice_number", "date", "line_items", "subtotal", "tax", "total"]}""";
        var done = inspect("vision:qwen3-vl-4b", "invoice.png",
                "Extract this invoice’s fields. Dates as YYYY-MM-DD, amounts as plain numbers.", schema);
        var json = (Map<?, ?>) done.get("json");
        assertNotNull(json, "not JSON: " + done.get("text"));
        assertEquals(2139.50, ((Number) json.get("total")).doubleValue(), 0.005, done.get("text").toString());
    }

    @Test
    @Models("qwen3-vl-4b")
    void defectsBoxTheDentedPart() throws Exception {
        String schema = """
                {"type": "object", "properties": {"defects": {"type": "array", "items": {"type": "object", "properties": {
                  "what": {"type": "string"},
                  "bbox_2d": {"type": "array", "items": {"type": "integer"}, "minItems": 4, "maxItems": 4}},
                  "required": ["what", "bbox_2d"]}}},
                 "required": ["defects"]}""";
        var done = inspect("vision:qwen3-vl-4b", "tray.png",
                "This is a tray of identical round parts. Find every part with a defect, such as a dent or a chip in "
                + "its rim. For each, say in a few words what is wrong and give its bounding box as bbox_2d "
                + "[x1, y1, x2, y2].", schema);
        var json = (Map<?, ?>) done.get("json");
        assertNotNull(json, "not JSON: " + done.get("text"));
        // The dented part (row 2, column 4) is centred at (575, 275) of the 1000×700 tray: (575, 393) on the 0-1000 grid.
        boolean boxed = ((List<?>) json.get("defects")).stream().map(d -> (List<?>) ((Map<?, ?>) d).get("bbox_2d"))
                .anyMatch(b -> inside(b, 575, 393));
        assertTrue(boxed, "no box around the dented part: " + done.get("text"));
    }

    @Test
    @Models("medgemma-4b")
    void reviewDescribesEachPartAndStops() throws Exception {
        var done = inspect("vision:medgemma-4b", "chest-xray.jpg",
                "Describe this chest X-ray for a clinician’s review: the projection and technique, then the lungs, "
                + "heart, mediastinum, bones and soft tissues, and anything that merits a closer look. Be factual, and "
                + "say what you cannot judge from the image.", null);
        String text = done.get("text").toString().toLowerCase(Locale.ROOT);
        for (String section : List.of("lungs", "heart", "mediastin", "bones"))
            assertTrue(text.contains(section), "no " + section + " in: " + done.get("text"));
    }

    /** Whether box [x1, y1, x2, y2] holds the point. */
    static boolean inside(List<?> box, int x, int y) {
        if (box == null || box.size() != 4) return false;
        double x1 = ((Number) box.get(0)).doubleValue(), y1 = ((Number) box.get(1)).doubleValue();
        double x2 = ((Number) box.get(2)).doubleValue(), y2 = ((Number) box.get(3)).doubleValue();
        return x1 <= x && x <= x2 && y1 <= y && y <= y2;
    }

    /** The preset's request, as the window sends it; its done event, having checked that the reply finished on its own. */
    Map<String, Object> inspect(String model, String sample, String prompt, String schema) throws Exception {
        var m = studio.catalog().find(model).orElseThrow();
        assumeTrue(m.available(), model + " isn't downloaded");
        String type = sample.endsWith(".png") ? "image/png" : "image/jpeg";
        String body = "{\"model\": \"" + model + "\", \"image\": \"data:" + type + ";base64," + base64(sample)
                + "\", \"prompt\": " + Json.write(prompt) + (schema == null ? "" : ", \"schema\": " + schema) + "}";
        var r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/inspect"))
                .timeout(Duration.ofMinutes(10)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        Map<String, Object> done = null;
        for (String block : r.body().split("\n\n")) {
            assertFalse(block.startsWith("event: error"), block);
            if (block.startsWith("event: done\n")) done = Json.object(block.substring(block.indexOf("data: ") + 6));
        }
        assertNotNull(done, r.body());
        long made = Json.num(done, "generatedTokens", -1), cap = Json.num(m.defaults(), "maxTokens", 1024);
        System.out.printf(Locale.ROOT, "%s on %s: %s after %d tokens of %d, %.1f s%n%s%n", model, sample,
                done.get("finishReason"), made, cap, Json.dbl(done, "seconds", 0), done.get("text"));
        assertEquals(false, done.get("stub"));
        assertEquals("stop", done.get("finishReason"), "it ran to the token cap: " + done.get("text"));
        assertTrue(made > 0 && made <= cap * MOST_OF_THE_CAP, made + " tokens of " + cap + ": " + done.get("text"));
        return done;
    }

    private static String base64(String sample) throws IOException {
        try (InputStream in = InspectPresetsIT.class.getResourceAsStream("/inspect-samples/" + sample)) {
            assertNotNull(in, sample);
            return Base64.getEncoder().encodeToString(in.readAllBytes());
        }
    }
}
