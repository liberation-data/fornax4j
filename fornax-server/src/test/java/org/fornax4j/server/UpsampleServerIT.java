package org.fornax4j.server;

import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.junit.jupiter.api.Timeout;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.fornax4j.Json.get;

/**
 * {@code upsample} on a Fornax4j Server's image routes with the real models (#825): FLUX 3 Image Klein, and its prompt
 * upsampler, the optional part {@code pup} of its set, each skipped unless it is in the Hugging Face cache (the
 * server never downloads the upsampler). A draw and an edit each ask for it; the reply's {@code revised_prompt} is the
 * caption drawn, a rewrite of the request rather than the request itself, and the images are drawn. The server is
 * started with no model, so each request loads the image set itself, after the upsampler is freed.
 */
// 65 minutes a test, not the build's 10 (#1290): its three requests wait up to 20 minutes each, and its own message says more than a JUnit timeout.
@Timeout(value = 65, unit = TimeUnit.MINUTES)
@Models({"flux3-klein", "unsloth/flux-3-image-klein-pup-GGUF/flux-3-image-klein-pup-Q8_0.gguf",
        "unsloth/flux-3-image-klein-pup-GGUF/mmproj-F16.gguf",
        "black-forest-labs/flux-3-image-klein-pup/system_prompts.json"})
class UpsampleServerIT {
    static final ModelSet KLEIN = ModelCatalog.require("flux3-klein");
    static final HttpClient HTTP = HttpClient.newHttpClient();

    @BeforeAll
    static void pulled() {
        FornaxHub hub = FornaxHub.standard();
        assumeTrue(hub.status(KLEIN).available(), "flux3-klein not downloaded: fornax pull flux3-klein");
        assumeTrue(hub.status(KLEIN.group(ModelCatalog.UPSAMPLER)).available(),
                "flux3-klein's prompt upsampler not downloaded: fornax pull flux3-klein --with pup");
    }

    /** The caption a reply's image was drawn from: not blank, a rewrite of the request, short enough to draw. */
    static String revised(Object reply, int i, String request) {
        Object caption = get(reply, "data", i, "revised_prompt");
        assertInstanceOf(String.class, caption, "no revised_prompt: " + get(reply, "data", i));
        String c = (String) caption;
        System.out.printf(Locale.ROOT, "revised_prompt (%d words):%n%s%n", c.split("\\s+").length, c);
        assertFalse(c.isBlank());
        assertNotEquals(request.strip(), c.strip(), "the request itself, not a rewrite of it");
        assertTrue(c.split("\\s+").length > request.split("\\s+").length, "no longer than the request: " + c);
        assertTrue(c.length() <= FornaxServer.MAX_IMAGE_PROMPT, c.length() + " characters");
        assertFalse(c.contains("<think") || c.contains("</think>"), "leaked its thinking: " + c);
        return c;
    }

    /** The reply's image i, decoded: a PNG of the size asked for. */
    static BufferedImage image(Object reply, int i, int width, int height) throws Exception {
        byte[] png = Base64.getDecoder().decode((String) get(reply, "data", i, "b64_json"));
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
        assertNotNull(img, "not a PNG");
        assertEquals(width, img.getWidth());
        assertEquals(height, img.getHeight());
        return img;
    }

    @Test
    void aDrawAndAnEditAreUpsampledAndSayWhatWasDrawn() throws Exception {
        try (var server = FornaxServer.builder().port(0).build().start()) {
            String base = "http://127.0.0.1:" + server.port() + "/v1";

            String request = "a lighthouse on a cliff at dusk";
            String body = org.fornax4j.api.internal.Json.write(Map.of("model", "flux3-klein", "prompt", request,
                    "size", "512x512", "steps", 4, "seed", 1, "n", 2, "upsample", true));
            var drawn = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/images/generations")).timeout(Duration.ofMinutes(20))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, drawn.statusCode(), drawn.body());
            Object j = org.fornax4j.Json.parse(drawn.body());
            String caption = revised(j, 0, request);
            assertEquals(caption, get(j, "data", 1, "revised_prompt"), "both images drawn from the one caption");
            image(j, 0, 512, 512);
            image(j, 1, 512, 512);

            // the same set not upsampled: no revised_prompt
            String plainBody = org.fornax4j.api.internal.Json.write(Map.of("model", "flux3-klein", "prompt", request,
                    "size", "256x256", "steps", 2, "seed", 1));
            var plain = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/images/generations")).timeout(Duration.ofMinutes(20))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(plainBody)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, plain.statusCode(), plain.body());
            assertNull(get(org.fornax4j.Json.parse(plain.body()), "data", 0, "revised_prompt"), "not upsampled");

            String edit = "make the ball green";
            var edited = HTTP.send(form(base + "/images/edits", Map.of("model", "flux3-klein", "prompt", edit, "steps", "4",
                    "seed", "1", "upsample", "true"), png(redBall())), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, edited.statusCode(), edited.body());
            Object e = org.fornax4j.Json.parse(edited.body());
            String editCaption = revised(e, 0, edit);
            assertTrue(editCaption.toLowerCase(Locale.ROOT).contains("green"), "the edit isn't in it: " + editCaption);
            image(e, 0, 512, 512);
        }
    }

    /** A red ball on a grey floor against a pale blue wall, to edit. */
    static BufferedImage redBall() {
        BufferedImage img = new BufferedImage(512, 512, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(new Color(170, 200, 230));
            g.fillRect(0, 0, 512, 340);
            g.setColor(new Color(120, 120, 120));
            g.fillRect(0, 340, 512, 172);
            g.setColor(new Color(210, 30, 30));
            g.fillOval(176, 216, 160, 160);
        } finally {
            g.dispose();
        }
        return img;
    }

    static byte[] png(BufferedImage img) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** A multipart form of these fields and one image file, as OpenAI's clients send an edit. */
    static HttpRequest form(String url, Map<String, String> fields, byte[] png) {
        String boundary = "fornax-it";
        var body = new ByteArrayOutputStream();
        for (var f : fields.entrySet())
            body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + f.getKey() + "\"\r\n\r\n"
                    + f.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"image\"; filename=\"ball.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.writeBytes(png);
        body.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(20))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
    }
}
