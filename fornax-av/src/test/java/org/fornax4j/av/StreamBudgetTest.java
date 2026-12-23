package org.fornax4j.av;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import org.fornax4j.Audio;
import org.fornax4j.Worker;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The one budget a decoder's streams share in its worker: input fed and not yet read, and PCM decoded and not yet
 * pulled. While it is full decoders pause until a pull makes room, and feeds that don't fit are refused (BACKLOGGED);
 * finish and close never wait on it; every way a stream ends gives back exactly its share.
 */
class StreamBudgetTest {
    /** 192 kHz stereo from 8 kHz mono: 96 bytes of PCM for each byte in. */
    static final Decode UP = Decode.DEFAULT.withSampleRate(192_000).withChannels(Channels.STEREO);

    @BeforeAll static void natives() { Natives.assumeBundled(); }

    /** A WAV header for 16-bit mono PCM at 8 kHz whose data runs {@code seconds}: its samples are fed after it. */
    static byte[] wavHeader(int seconds) {
        int data = seconds * 16000;
        ByteBuffer h = ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        h.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36 + data).put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .putInt(16).putShort((short) 1).putShort((short) 1).putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(data);
        return h.array();
    }

    /** {@code bytes} of a quiet 16-bit sine. */
    static byte[] pcm(int bytes) {
        ByteBuffer b = ByteBuffer.allocate(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; b.remaining() >= 2; i++) b.putShort((short) (1000 * Math.sin(2 * Math.PI * 440 * i / 8000.0)));
        return b.array();
    }

    /** A whole WAV file of {@code seconds}: its header and its samples. */
    static byte[] wav(int seconds) {
        byte[] h = wavHeader(seconds), s = pcm(seconds * 16000);
        byte[] all = Arrays.copyOf(h, h.length + s.length);
        System.arraycopy(s, 0, all, h.length, s.length);
        return all;
    }

    /**
     * What the worker's streams hold once their decoders have done what they will until a call: none of them working
     * (each waiting for input or for room, or ended), and what they hold the same across a look a little later. Not
     * just unchanged for a while, which a decoder starved of the CPU on a busy machine also is (#1240).
     */
    static AudioDecoder.Held settled(AudioDecoder d) throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        AudioDecoder.Held last = null;
        int working = -1;
        while (System.nanoTime() < until) {
            working = d.workingInWorker();
            AudioDecoder.Held now = d.heldInWorker();
            if (working == 0 && now.equals(last) && d.workingInWorker() == 0) return now;
            last = working == 0 ? now : null;
            Thread.sleep(50);
        }
        throw new AssertionError("the worker's streams didn't settle: " + working + " still decoding, holding " + d.heldInWorker());
    }

    /** Feeds {@code chunk} once, or answers false when it is refused as BACKLOGGED (the chunk then not taken). */
    static boolean fed(PushDecoder s, ByteBuffer chunk) {
        int at = chunk.position();
        try {
            s.feed(chunk);
            return true;
        } catch (AvException e) {
            assertEquals(AvException.Reason.BACKLOGGED, e.reason(), e.getMessage());
            assertEquals(at, chunk.position(), "a refused chunk isn't taken");
            return false;
        }
    }

    /** Runs {@code r}, and fails unless it is done within {@code seconds}. */
    static long promptly(int seconds, Runnable r) {
        long t = System.nanoTime();
        r.run();
        long ms = (System.nanoTime() - t) / 1_000_000;
        assertTrue(ms < seconds * 1000L, "took " + ms + " ms");
        return ms;
    }

    /** One stream's PCM as it comes, held to a one-shot decode of the same input, sample by sample. */
    static final class Compared {
        final Audio whole;
        int at;

        Compared(Audio whole) { this.whole = whole; }

        void add(Audio a) {
            int n = a.left().length;
            if (n == 0) return;
            assertEquals(whole.sampleRate(), a.sampleRate());
            assertTrue(at + n <= whole.left().length, "no more than the whole decode: " + (at + n) + " > " + whole.left().length);
            assertArrayEquals(Arrays.copyOfRange(whole.left(), at, at + n), a.left(), "left, from frame " + at);
            assertArrayEquals(Arrays.copyOfRange(whole.right(), at, at + n), a.right(), "right, from frame " + at);
            at += n;
        }

        boolean done() { return at == whole.left().length; }
    }

    /**
     * Many streams, each fed its whole input and never pulled, under a small worker heap with its default budget: their
     * decoders pause once what the streams hold fills the budget (feeds that don't fit are refused), so the worker's
     * heap isn't run out and it stands. Pulling then drains it: decoding goes on, every stream ends with the same PCM as
     * a one-shot decode of its input, and nothing is held after.
     */
    @Test void manyStreamsNeverPulledStayWithinTheBudgetUntilPulled() throws Exception {
        final int streams = 20, seconds = 6, chunk = 4 << 10;   // some 9 MB of PCM a stream: 180 MB in all, past a 96 MiB heap
        byte[] input = wav(seconds);
        try (AudioDecoder d = Confined.decoder(Worker.Options.DEFAULT.withJvmArgs("-Xmx96m"))) {
            long budget = d.streamBudget();
            assertEquals(12L << 20, budget, "an eighth of the heap");
            Compared[] out = new Compared[streams];
            Audio whole = d.decode(input, UP);
            int starts = d.worker().starts();
            long pid = d.worker().pid();
            PushDecoder[] s = new PushDecoder[streams];
            int[] at = new int[streams];
            for (int i = 0; i < streams; i++) {
                s[i] = d.stream(UP);
                out[i] = new Compared(whole);
            }

            // fed in turn, a refused chunk tried again next round, never pulled: until even a settled worker refuses
            boolean refusedSettled = false;
            for (int round = 0; round < 10_000; round++) {
                boolean any = false;
                for (int i = 0; i < streams; i++) {
                    if (at[i] == input.length) continue;
                    ByteBuffer c = ByteBuffer.wrap(input, at[i], Math.min(chunk, input.length - at[i]));
                    if (fed(s[i], c)) {
                        at[i] = c.position();
                        any = true;
                    }
                }
                AudioDecoder.Held h = d.heldInWorker();
                assertTrue(h.total() <= budget, "within the budget: " + h);
                if (any) {
                    refusedSettled = false;   // taken: only a settled worker's refusals end it
                    continue;
                }
                if (refusedSettled) break;
                settled(d);
                refusedSettled = true;
            }
            AudioDecoder.Held full = settled(d);
            assertEquals(streams, full.streams());
            assertTrue(full.total() <= budget && full.unread() <= AvService.inputShare(budget), "within the budget: " + full);
            assertTrue(full.paused() > 0, "decoders pause for a pull: " + full);
            assertEquals(starts, d.worker().starts(), "the worker stood");
            assertEquals(pid, d.worker().pid());

            // pulled in turn: decoding goes on, the rest of the input going in as there is room, until pulls find no more
            long until = System.nanoTime() + Duration.ofMinutes(3).toNanos();
            boolean quietSettled = false;
            while (true) {
                assertTrue(System.nanoTime() < until, "pulls drain the streams in time");
                boolean any = false;
                for (int i = 0; i < streams; i++) {
                    Audio a = s[i].pull();
                    out[i].add(a);
                    any |= a.left().length > 0;
                    while (at[i] < input.length) {
                        ByteBuffer c = ByteBuffer.wrap(input, at[i], Math.min(chunk, input.length - at[i]));
                        if (!fed(s[i], c)) break;
                        at[i] = c.position();
                        any = true;
                    }
                }
                assertTrue(d.heldInWorker().total() <= budget);
                if (any) {
                    quietSettled = false;
                    continue;
                }
                if (quietSettled) break;
                settled(d);
                quietSettled = true;
            }
            AudioDecoder.Held drained = d.heldInWorker();
            assertEquals(0, drained.pcm(), "pulled: " + drained);
            assertEquals(0, drained.paused(), "no decoder waits for room: " + drained);
            for (int i = 0; i < streams; i++) {
                assertEquals(input.length, at[i], "stream " + i + " was fed its whole input");
                assertTrue(out[i].at > whole.left().length * 9L / 10, "stream " + i + " came out by pulls: " + out[i].at + " of " + whole.left().length);
            }
            for (int i = 0; i < streams; i++) {
                out[i].add(s[i].finish());
                assertTrue(out[i].done(), "stream " + i + ": " + out[i].at + " of " + whole.left().length + " frames");
            }
            assertEquals(new AudioDecoder.Held(0, 0, 0, 0, budget), d.heldInWorker(), "nothing is held once every stream is done");
            assertEquals(starts, d.worker().starts());
            assertEquals(pid, d.worker().pid());
        }
    }

    /**
     * A stream whose decoder is paused, the budget full, still closes and finishes at once (finish takes its blocks past
     * the budget as they come); the other streams' calls answer meanwhile; and the decoder itself closes promptly with
     * paused streams in it.
     */
    @Test void aPausedStreamClosesAndFinishesPromptly() throws Exception {
        final long budget = 4L << 20;
        byte[] input = wav(4);   // some 6 MB of PCM: past the budget by itself
        AudioDecoder d = Confined.decoder(Worker.Options.DEFAULT, Confinement.DEFAULT.withStreamBudget(budget));
        try {
            Audio whole = d.decode(input, UP);
            PushDecoder closed = d.stream(UP), finished = d.stream(UP), other = d.stream(UP);

            // one stream fills the budget and pauses: the others' calls answer at once, the worker refusing a feed
            closed.feed(ByteBuffer.wrap(input));
            AudioDecoder.Held h = settled(d);
            assertEquals(1, h.paused(), h.toString());
            assertTrue(h.total() <= budget && h.total() > budget / 2, h.toString());
            promptly(5, () -> assertTrue(!fed(other, ByteBuffer.wrap(new byte[1 << 20])), "past the room a paused decoder leaves"));
            promptly(5, () -> assertEquals(0, other.pull().left().length));

            // closed while paused: at once, and exactly its share comes back
            promptly(5, closed::close);
            assertEquals(new AudioDecoder.Held(2, 0, 0, 0, budget), settled(d));

            // two streams fed whole (the second as pulls of the first make room), never pulled again: the budget fills
            Compared f = new Compared(whole);
            finished.feed(ByteBuffer.wrap(input));
            long until = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (!fed(other, ByteBuffer.wrap(input))) {
                assertTrue(System.nanoTime() < until, "room for the second stream's input");
                f.add(finished.pull());
            }
            h = settled(d);
            assertTrue(h.paused() > 0 && h.total() <= budget, h.toString());

            // finished with the budget full: it decodes past it, block by block, whoever holds the rest
            promptly(20, () -> f.add(finished.finish()));
            assertTrue(f.done(), f.at + " of " + whole.left().length + " frames");
            Compared o = new Compared(whole);
            promptly(20, () -> {
                o.add(other.pull());
                o.add(other.finish());
            });
            assertTrue(o.done(), o.at + " of " + whole.left().length + " frames");
            assertEquals(new AudioDecoder.Held(0, 0, 0, 0, budget), d.heldInWorker(), "nothing is held once every stream is done");

            // the decoder closes promptly, a stream in it paused
            PushDecoder paused = d.stream(UP);
            paused.feed(ByteBuffer.wrap(input));
            assertEquals(1, settled(d).paused());
        } finally {
            promptly(10, d::close);
        }
    }

    /**
     * The budget across a decoder's streams, and the worker keeping to it whatever the caller checked: a feed that
     * doesn't fit is refused (BACKLOGGED), only that feed, the stream going on; a chunk larger than the input's half of
     * the budget is refused every time; a stream closed, failed or finished gives back exactly its share.
     */
    @Test void theWorkersStreamsShareOneBudget() throws Exception {
        final int budget = 512 << 10, chunk = 8 << 10;
        Decode slow = Decode.DEFAULT.withSampleRate(16_000);   // 4 bytes of PCM for each byte in: some PCM, some input held
        try (AudioDecoder d = Confined.decoder(Worker.Options.DEFAULT, Confinement.DEFAULT.withStreamBudget(budget))) {
            assertEquals(budget, d.streamBudget());
            PushDecoder failing = d.stream(slow.withMaxDecodedBytes(1L << 20));   // fails once pulled past 1 MiB of PCM
            PushDecoder closing = d.stream(slow);
            PushDecoder refused = d.stream(slow);
            PushDecoder[] streams = {failing, closing, refused};
            for (PushDecoder s : streams) s.feed(ByteBuffer.wrap(wavHeader(600)));

            // fed in turn until even a settled worker refuses: the budget is spent, whichever stream a feed is for
            long[] fed = new long[3];
            boolean refusedSettled = false;
            for (int round = 0; round < 10_000; round++) {
                boolean any = false;
                for (int i = 0; i < 3; i++)
                    if (fed(streams[i], ByteBuffer.wrap(pcm(chunk)))) {
                        fed[i] += chunk;
                        any = true;
                    }
                if (any) {
                    refusedSettled = false;   // taken: only a settled worker's refusals end it
                    continue;
                }
                if (refusedSettled) break;
                settled(d);
                refusedSettled = true;
            }
            AudioDecoder.Held h = settled(d);
            assertTrue(h.total() <= budget && h.unread() <= budget / 2, "within the budget: " + h);
            assertTrue(h.total() > budget - chunk || h.unread() > budget / 2 - chunk, "spent up to the budget: " + h);
            // Whether a decoder is paused here depends on how fast the decoders kept up with the feeds: decoded as fast
            // as fed, every stream's input is read and its PCM fits, and none waits for room (#1240). What holds either
            // way, settled: the budget holds PCM, and a stream with input unread is paused for room, not decoding it
            assertTrue(h.pcm() > 0, "decoded, unpulled: " + h);
            assertTrue(h.unread() == 0 || h.paused() > 0, "a decoder with input unread pauses for a pull: " + h);
            assertTrue(fed[0] > 0 && fed[1] > 0 && fed[2] > 0, "every stream holds some of it");

            // refused by the worker: the caller checks only a chunk larger than the input's half of the budget
            ByteBuffer held = ByteBuffer.wrap(pcm(chunk));
            AvException e = assertThrows(AvException.class, () -> refused.feed(held));
            assertEquals(AvException.Reason.BACKLOGGED, e.reason());
            assertTrue(e.getMessage().contains("(its stream budget is " + budget + " bytes)"), e.getMessage());
            assertEquals(0, held.position(), "a refused chunk isn't taken");
            AvException whole = assertThrows(AvException.class, () -> refused.feed(ByteBuffer.wrap(new byte[budget / 2 + 1])));
            assertEquals(AvException.Reason.BACKLOGGED, whole.reason());
            assertTrue(whole.getMessage().contains("larger than the most unread input"), whole.getMessage());
            AudioDecoder.Result direct = AudioDecoder.Result.read(d.call("stream.feed",
                    new org.fornax4j.Wire.Out().longValue(refused.id).bytes(new byte[budget / 2 + 1]).toBytes(), slow.timeLimit(), x -> {}));
            assertEquals(AvException.Reason.BACKLOGGED.ordinal() + 1, direct.status(), direct.message());
            assertEquals(h, d.heldInWorker(), "nothing of the refused feeds was kept");

            // closed, a stream gives back its share; the others' paused decoders may take the room
            closing.close();
            h = settled(d);
            assertEquals(2, h.streams());
            assertTrue(h.total() <= budget, h.toString());

            // pulled (and fed), the failing stream decodes past its 1 MiB of PCM and fails: it gives back its share too.
            // The other stream is pulled as well: left unpulled, it would keep its share, and could pause this one for good
            AvException tooLarge = assertThrows(AvException.class, () -> {
                while (true) {
                    try {
                        failing.feed(ByteBuffer.wrap(pcm(chunk)));
                    } catch (AvException x) {
                        if (x.reason() != AvException.Reason.BACKLOGGED) throw x;   // its failure may come with a feed, or a pull
                    }
                    failing.pull();
                    refused.pull();
                }
            });
            assertEquals(AvException.Reason.TOO_LARGE, tooLarge.reason(), tooLarge.getMessage());
            failing.close();
            assertEquals(1, settled(d).streams());

            // the refused stream goes on: pulled, its decoder reads on, and the chunk goes in
            while (!fed(refused, held)) refused.pull();
            assertEquals(chunk, held.position());
            Audio rest = refused.finish();
            assertEquals(16_000, rest.sampleRate());
            assertEquals(new AudioDecoder.Held(0, 0, 0, 0, budget), d.heldInWorker(), "nothing is held once every stream is done");
        }
    }

    /**
     * Unread input takes at most half the budget, even with room left in the whole: a feed past that half is refused
     * (BACKLOGGED), so a decoder paused with a chunk unread is never left without room for its PCM. Pulled, the
     * decoder goes on: the input drains, feeds are taken again, and the streams keep within the budget throughout.
     */
    @Test void unreadInputTakesAtMostHalfTheBudgetAndDecodingGoesOn() throws Exception {
        final int budget = 256 << 10, half = budget / 2, small = 1 << 10;
        Decode six = Decode.DEFAULT.withSampleRate(48_000);   // 12 bytes of PCM for each byte in, in blocks of some 48 KiB
        try (AudioDecoder d = Confined.decoder(Worker.Options.DEFAULT, Confinement.DEFAULT.withStreamBudget(budget))) {
            PushDecoder s = d.stream(six);
            s.feed(ByteBuffer.wrap(wavHeader(600)));
            assertEquals(0, settled(d).unread(), "the header read");
            // one chunk of half the budget: it counts as unread until read whole, and its PCM fills the rest, so the
            // decoder pauses partway through it, with room left in the budget but none in the input's half
            s.feed(ByteBuffer.wrap(pcm(half)));
            AudioDecoder.Held h = settled(d);
            assertEquals(1, h.paused(), "paused, a chunk unread: " + h);
            while (fed(s, ByteBuffer.wrap(pcm(small)))) {
                // until refused
            }
            h = settled(d);
            assertTrue(h.unread() <= AvService.inputShare(budget), "unread input within half the budget: " + h);
            assertTrue(h.total() + small <= budget, "refused for the input's half, not the whole budget: " + h);
            assertTrue(!fed(s, ByteBuffer.wrap(pcm(small))), "a feed past the input's half is refused");

            // pulled in turn and fed: decoding goes on, the input drains, and feeds are taken again
            long pulled = 0, fedAfter = 0;
            long until = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (fedAfter < 4L * budget) {
                assertTrue(System.nanoTime() < until, "decoding went on: " + pulled + " bytes pulled, " + fedAfter + " fed, " + d.heldInWorker());
                pulled += (long) s.pull().left().length * Float.BYTES;
                while (fed(s, ByteBuffer.wrap(pcm(small)))) fedAfter += small;
                AudioDecoder.Held now = d.heldInWorker();
                assertTrue(now.total() <= budget && now.unread() <= AvService.inputShare(budget), "within the budget: " + now);
            }
            assertTrue(pulled > 4L * budget, "pulls return audio: " + pulled);
            s.finish();
            assertEquals(new AudioDecoder.Held(0, 0, 0, 0, budget), d.heldInWorker(), "nothing is held once the stream is done");
        }
    }

    /**
     * The worker copies a feed in before it can check it against the budget: a chunk as large as the default budget,
     * sent to the worker while the streams hold the budget's worth, is refused (BACKLOGGED), not the worker's heap run
     * out (which would end the worker, and every stream in it).
     */
    @Test void aLargeFeedRefusedAtTheDefaultBudgetLeavesTheWorkerStanding() throws Exception {
        Decode up = UP.withMaxInputBytes(1L << 30);
        try (AudioDecoder d = Confined.decoder(Worker.Options.DEFAULT.withJvmArgs("-Xmx96m"))) {   // the default budget, of a small heap
            long budget = d.streamBudget();
            PushDecoder s = d.stream(up);
            int starts = d.worker().starts();
            s.feed(ByteBuffer.wrap(wavHeader(60_000)));
            byte[] mib = pcm(1 << 20);
            while (fed(s, ByteBuffer.wrap(mib))) {
                // until the budget is spent
            }
            settled(d);
            // straight to the worker, past the caller's own check
            AudioDecoder.Result r = AudioDecoder.Result.read(d.call("stream.feed",
                    new org.fornax4j.Wire.Out().longValue(s.id).bytes(new byte[(int) budget]).toBytes(), up.timeLimit(), x -> {}));
            assertEquals(AvException.Reason.BACKLOGGED.ordinal() + 1, r.status(), r.message());
            assertEquals(starts, d.worker().starts(), "the worker stood");
            assertTrue(s.pull().left().length > 0, "and the stream goes on");
        }
    }
}
