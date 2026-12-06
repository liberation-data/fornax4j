package org.liberationdata.fornax.server;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.function.Supplier;

/**
 * A JSON reply with binary values in it as base64 strings ({@code /v1/images/generations}' {@code b64_json} PNGs,
 * {@code /v1/audio/stems}' WAVs), written out as it goes rather than built whole first. Four stems of a 4-minute song
 * are about 170 MB of WAV, 226 MB as base64; built as one document, a reply would be held several times over (each
 * value's bytes, its base64 string, the document's string and its bytes). Here each value's bytes are made only as it is
 * written ({@link Binary}) and encoded straight to the client, so a reply holds one value's bytes at a time. The two
 * routes share it, so that their base64 is written one way.
 */
final class Base64Json {
    private Base64Json() {}

    /** A binary value, its bytes made only as it is written, then dropped: a WAV encoded from a stem, a PNG. */
    record Binary(Supplier<byte[]> bytes) {
        /** Bytes already made (a PNG the engine gave). */
        static Binary of(byte[] bytes) { return new Binary(() -> bytes); }
    }

    /**
     * {@code v} as JSON to {@code out}: a Map's entries in order, an Iterable's items, a {@link Binary} as a base64
     * string, and anything else as {@link Json#write} writes it. {@code out} is left open.
     */
    static void write(OutputStream out, Object v) throws IOException {
        switch (v) {
            case null -> raw(out, "null");
            case Binary b -> {
                out.write('"');
                // the encoder's close writes its last bytes and padding, and would close out too
                try (OutputStream base64 = Base64.getEncoder().wrap(new FilterOutputStream(out) {
                    @Override public void write(byte[] bytes, int off, int len) throws IOException { out.write(bytes, off, len); }
                    @Override public void close() {}
                })) { base64.write(b.bytes().get()); }
                out.write('"');
            }
            case Map<?, ?> m -> {
                out.write('{');
                boolean first = true;
                for (var e : m.entrySet()) {
                    if (!first) out.write(',');
                    first = false;
                    raw(out, org.liberationdata.fornax.api.internal.Json.quote(String.valueOf(e.getKey())));
                    out.write(':');
                    write(out, e.getValue());
                }
                out.write('}');
            }
            case Iterable<?> items -> {
                out.write('[');
                boolean first = true;
                for (Object item : items) {
                    if (!first) out.write(',');
                    first = false;
                    write(out, item);
                }
                out.write(']');
            }
            default -> raw(out, Json.write(v));
        }
    }

    private static void raw(OutputStream out, String json) throws IOException { out.write(json.getBytes(StandardCharsets.UTF_8)); }
}
