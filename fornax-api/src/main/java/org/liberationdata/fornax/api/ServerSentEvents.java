package org.liberationdata.fornax.api;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.function.LongFunction;

/**
 * A server's stream of server-sent events, a chat's or speech's, read event by event with a cap on its size: no event's
 * data may pass {@code max} bytes, nor any line {@code max} and its field's name ({@code "data: "}), so that a server
 * (or something at its address) that sends a line without end, or data lines without a blank line between, can't make
 * this client hold more. Passing it is the exception {@code tooLarge} makes, thrown before more of the stream is read.
 *
 * <p>Lines end at {@code \n}, {@code \r\n} or {@code \r}, as server-sent events have them; each is UTF-8.
 */
final class ServerSentEvents {
    private final InputStream in;
    private final long max;
    /** The most a line may take: {@link #max}, and room for the field's name before the data ({@code "data: "}). */
    private final long maxLine;
    private final LongFunction<RuntimeException> tooLarge;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final byte[] buffer = new byte[8192];
    private int at, end;
    /** The last line ended at a {@code \r}: a {@code \n} straight after it ends nothing more. */
    private boolean afterCr;

    /** {@code tooLarge} is given the cap, {@code max}, and makes what passing it throws. */
    ServerSentEvents(InputStream in, long max, LongFunction<RuntimeException> tooLarge) {
        if (max <= 0) throw new IllegalArgumentException("a stream's cap must be positive, not " + max);
        this.in = in;
        this.max = max;
        this.maxLine = max + "data: ".length();
        this.tooLarge = tooLarge;
    }

    /**
     * The data of the next event: its data lines joined by newlines, as SSE has it, stripped, once the blank line that
     * ends it comes; null at the stream's end. Each comment's text (after the colon) goes to {@code comment},
     * keep-alives among them; other fields are passed over, as other clients pass them.
     */
    String next(Consumer<String> comment) throws IOException {
        StringBuilder event = null;
        long size = 0;
        for (String l; (l = line()) != null; ) {
            if (l.startsWith("data:")) {
                int field = l.startsWith("data: ") ? 6 : 5;
                String d = l.substring(field);
                // in bytes as they came, the line's still held: a character may have taken up to four
                size += (event == null ? 0 : 1) + line.size() - field;
                if (size > max) throw tooLarge.apply(max);
                event = event == null ? new StringBuilder(d) : event.append('\n').append(d);
            } else if (l.startsWith(":")) comment.accept(l.substring(1).strip());
            else if (l.isEmpty() && event != null) return event.toString().strip();
        }
        return null;
    }

    /** The next line, without its end; null at the stream's end. A last line without an end is a line. */
    private String line() throws IOException {
        line.reset();
        while (true) {
            if (at == end) {
                end = in.read(buffer);
                at = 0;
                if (end <= 0) {
                    end = 0;
                    return line.size() > 0 ? done() : null;
                }
            }
            if (afterCr) {
                afterCr = false;
                if (buffer[at] == '\n') at++;
                continue;
            }
            int start = at;
            while (at < end && buffer[at] != '\n' && buffer[at] != '\r') at++;
            if (line.size() + (at - start) > maxLine) throw tooLarge.apply(max);
            line.write(buffer, start, at - start);
            if (at < end) {
                afterCr = buffer[at] == '\r';
                at++;
                return done();
            }
        }
    }

    private String done() { return line.toString(StandardCharsets.UTF_8); }
}
