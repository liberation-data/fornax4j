package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class MultipartTest {
    @Test void fieldsAndAFile() {
        byte[] file = {0, 13, 10, 45, 45, (byte) 0xff};   // binary, with CR LF and "--" in it
        String head = "--XyZ\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nwhisper-base.en\r\n"
                + "--XyZ\r\nContent-Disposition: form-data; name=\"file\"; filename=\"talk.wav\"\r\nContent-Type: audio/wav\r\n\r\n";
        byte[] tail = "\r\n--XyZ--\r\n".getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[head.length() + file.length + tail.length];
        System.arraycopy(head.getBytes(StandardCharsets.UTF_8), 0, body, 0, head.length());
        System.arraycopy(file, 0, body, head.length(), file.length);
        System.arraycopy(tail, 0, body, head.length() + file.length, tail.length);
        var parts = Multipart.parse("multipart/form-data; boundary=XyZ", body);
        assertEquals("whisper-base.en", parts.get("model").text());
        assertNull(parts.get("model").fileName());
        assertEquals("talk.wav", parts.get("file").fileName());
        assertArrayEquals(file, parts.get("file").bytes());
        assertArrayEquals(file, Multipart.parse("multipart/form-data; boundary=\"XyZ\"", body).get("file").bytes(), "a quoted boundary");
    }

    /** A name sent again is kept each time, in order, by all(); parse() keeps the last, by name. */
    @Test void aRepeatedNameIsKeptEachTimeInOrder() {
        String body = "--b\r\nContent-Disposition: form-data; name=\"image\"; filename=\"a.png\"\r\n\r\nA\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"image[]\"; filename=\"b.png\"\r\n\r\nB\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"image\"; filename=\"c.png\"\r\n\r\nC\r\n--b--\r\n";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        var all = Multipart.all("multipart/form-data; boundary=b", bytes);
        assertEquals(java.util.List.of("image", "image[]", "image"), all.stream().map(Multipart.Part::name).toList());
        assertEquals(java.util.List.of("A", "B", "C"), all.stream().map(Multipart.Part::text).toList());
        assertEquals("C", Multipart.parse("multipart/form-data; boundary=b", bytes).get("image").text());
        assertEquals("m", Multipart.model(java.util.Map.of("model", new Multipart.Part("model", null, " m ".getBytes(StandardCharsets.UTF_8))), null));
        assertEquals("d", Multipart.model(java.util.Map.of(), "d"), "the default for none");
        assertEquals("model", assertThrows(ApiError.class, () -> Multipart.model(java.util.Map.of(), null)).param);
    }

    /** A body of more parts than any form here has is refused before its parts are copied out of it. */
    @Test void tooManyPartsAreRefused() {
        String part = "--b\r\nContent-Disposition: form-data; name=\"x\"\r\n\r\n\r\n";
        byte[] most = (part.repeat(Multipart.MAX_PARTS) + "--b--\r\n").getBytes(StandardCharsets.UTF_8);
        assertEquals(Multipart.MAX_PARTS, Multipart.all("multipart/form-data; boundary=b", most).size());
        byte[] more = (part.repeat(Multipart.MAX_PARTS + 1) + "--b--\r\n").getBytes(StandardCharsets.UTF_8);
        var e = assertThrows(ApiError.class, () -> Multipart.all("multipart/form-data; boundary=b", more));
        assertEquals(400, e.status);
        assertEquals("a multipart body can have at most " + Multipart.MAX_PARTS + " parts", e.getMessage());
    }

    @Test void mistakes() {
        byte[] b = "x".getBytes(StandardCharsets.UTF_8);
        assertThrows(ApiError.class, () -> Multipart.parse("application/json", b));
        assertThrows(ApiError.class, () -> Multipart.parse("multipart/form-data", b));
        assertThrows(ApiError.class, () -> Multipart.parse("multipart/form-data; boundary=q", b));
        assertThrows(ApiError.class, () -> Multipart.parse("multipart/form-data; boundary=q",
                "--q\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\nunterminated".getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * The boundary is the header's, so its length is the client's choice: a long one of dashes, over a body of dashes,
     * made each search for it cost its length at every byte (20000 dashes over 1 MB took 7 s, a 64 MB body hours).
     */
    @Test void aBoundaryLongerThanRfc2046sIsRefusedAtOnce() {
        String longest = "a".repeat(70);
        assertEquals("x", Multipart.parse("multipart/form-data; boundary=" + longest,
                ("--" + longest + "\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\nx\r\n--" + longest + "--\r\n")
                        .getBytes(StandardCharsets.UTF_8)).get("a").text(), "70 characters, RFC 2046's most, is taken");

        byte[] dashes = new byte[1 << 20];
        Arrays.fill(dashes, (byte) '-');
        for (int i = 20_001; i < dashes.length; i += 20_002) dashes[i] = 'x';
        var e = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertThrows(ApiError.class,
                () -> Multipart.parse("multipart/form-data; boundary=" + "-".repeat(20_000), dashes)));
        assertEquals(400, e.status);
        assertTrue(e.getMessage().contains("70"), e.getMessage());
        assertThrows(ApiError.class, () -> Multipart.parse("multipart/form-data; boundary=" + "a".repeat(71), dashes));
    }
}
