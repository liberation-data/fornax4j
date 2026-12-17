package org.fornax4j.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.fornax4j.Audio;
import org.fornax4j.api.plugin.AudioDecodeException;
import org.fornax4j.api.plugin.AudioDecoder;
import org.fornax4j.api.plugin.DecodeOptions;
import org.fornax4j.api.plugin.DecodedAudio;
import org.fornax4j.av.AvException;
import org.fornax4j.av.Channels;
import org.fornax4j.av.Decode;
import org.junit.jupiter.api.Test;

class PluginAudioTest {

    /** A backend that decodes as {@code answer} says, and records what it was asked. */
    static class Fake implements PluginAudio.Backend {
        final String unavailable;
        boolean settled = true;
        final BiFunction<byte[], Decode, Audio> answer;
        final List<Decode> asked = new ArrayList<>();
        boolean closed;

        Fake(String unavailable, BiFunction<byte[], Decode, Audio> answer) {
            this.unavailable = unavailable;
            this.answer = answer;
        }

        @Override public Optional<org.fornax4j.av.AudioDecoder.Unavailable> unavailable() {
            return Optional.ofNullable(unavailable).map(r -> new org.fornax4j.av.AudioDecoder.Unavailable(r, settled));
        }

        @Override public synchronized Audio decode(byte[] input, Decode options) {
            asked.add(options);
            return answer.apply(input, options);
        }

        @Override public void close() { closed = true; }
    }

    private static final Audio MONO = Audio.ofMono(new float[] {0.1f, 0.2f, 0.3f}, 16000);

    private static AudioDecoder offered(Fake fake) { return new PluginAudio(() -> fake).decoder().orElseThrow(); }

    @Test
    void aServerThatCantDecodeOffersNoneAndAsksOnce() {
        AtomicInteger opened = new AtomicInteger();
        Fake fake = new Fake("fornax-av decodes only on Linux for now", (i, d) -> MONO);
        List<String> log = new ArrayList<>();
        PluginAudio audio = new PluginAudio(() -> { opened.incrementAndGet(); return fake; }, log::add);
        assertTrue(audio.decoder().isEmpty());
        assertTrue(audio.decoder().isEmpty());
        assertEquals(1, opened.get());
        assertTrue(fake.closed, "a decoder that can't decode isn't kept");
        // in the server's own log (Builder.log, the fornax command's stderr), once, saying why
        assertEquals(List.of("plugins can't decode audio on this server: fornax-av decodes only on Linux for now"), log);
    }

    @Test
    void anInterruptedCheckIsntAnAnswerSoTheNextAskChecksAgain() {
        List<String> logged = new ArrayList<>();
        AtomicInteger opened = new AtomicInteger();
        PluginAudio audio = new PluginAudio(() -> opened.incrementAndGet() == 1
                ? new Fake("interrupted while asking fornax-av-sandbox for the Landlock ABI", (i, d) -> MONO) {
                    @Override public Optional<org.fornax4j.av.AudioDecoder.Unavailable> unavailable() {
                        Thread.currentThread().interrupt();   // as the ABI probe does when its wait is interrupted
                        return super.unavailable();
                    }
                }
                : new Fake(null, (i, d) -> MONO), logged::add);
        assertTrue(audio.decoder().isEmpty());
        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
        assertTrue(logged.isEmpty(), "an interrupted check says nothing: " + logged);
        assertTrue(audio.decoder().isPresent(), "the next ask checks again");
        assertEquals(2, opened.get());
        assertTrue(logged.isEmpty());
    }

    @Test
    void aCheckWithNoAnswerYetIsntKeptSoTheNextAskChecksAgain() {
        List<String> logged = new ArrayList<>();
        AtomicInteger opened = new AtomicInteger();
        PluginAudio audio = new PluginAudio(() -> {
            if (opened.incrementAndGet() > 1) return new Fake(null, (i, d) -> MONO);
            Fake unanswered = new Fake("fornax-av didn't start its worker: fornax-av-sandbox --abi didn't answer", (i, d) -> MONO);
            unanswered.settled = false;
            return unanswered;
        }, logged::add);
        assertTrue(audio.decoder().isEmpty());
        assertFalse(Thread.currentThread().isInterrupted());
        assertTrue(logged.isEmpty(), "a check with no answer says nothing: " + logged);
        assertTrue(audio.decoder().isPresent(), "the next ask checks again");
        assertEquals(2, opened.get());
    }

    @Test
    void oneDecoderIsSharedByEveryPluginAndEndsWithTheServer() {
        AtomicInteger opened = new AtomicInteger();
        Fake fake = new Fake(null, (i, d) -> MONO);
        PluginAudio audio = new PluginAudio(() -> { opened.incrementAndGet(); return fake; });
        assertSame(audio.decoder().orElseThrow(), audio.decoder().orElseThrow());
        assertEquals(1, opened.get());
        AudioDecoder d = audio.decoder().orElseThrow();
        audio.close();
        assertTrue(fake.closed);
        assertThrows(IllegalStateException.class, () -> d.decode(new byte[4]));
    }

    @Test
    void aServerClosedBeforeAnyPluginAskedOffersNone() {
        PluginAudio audio = new PluginAudio(() -> { throw new AssertionError("opened"); });
        audio.close();
        assertTrue(audio.decoder().isEmpty());
    }

    @Test
    void theOptionsGoToFornaxAvAsTheyAre() {
        Fake fake = new Fake(null, (i, d) -> MONO);
        offered(fake).decode(new byte[4], DecodeOptions.DEFAULT.withSampleRate(16000).withChannels(1)
                .withMaxDuration(Duration.ofMinutes(2)).withMaxInputBytes(1000).withMaxDecodedBytes(2000)
                .withContainers("ogg").withCodecs("opus"));
        Decode d = fake.asked.getFirst();
        assertEquals(16000, d.sampleRate());
        assertEquals(Channels.MONO, d.channels());
        assertEquals(Duration.ofMinutes(2), d.maxDuration());
        assertEquals(1000, d.maxInputBytes());
        assertEquals(2000, d.maxDecodedBytes());
        assertEquals(java.util.Set.of("ogg"), d.containers());
        assertEquals(java.util.Set.of("opus"), d.codecs());
        assertTrue(d.timeLimit().compareTo(Duration.ofSeconds(60)) <= 0);
        assertEquals(Channels.STEREO, PluginAudio.fornaxAv(DecodeOptions.DEFAULT.withChannels(2), Duration.ofSeconds(1)).channels());
        assertEquals(Channels.ORIGINAL, PluginAudio.fornaxAv(DecodeOptions.DEFAULT, Duration.ofSeconds(1)).channels());
    }

    @Test
    void aContainerTheBuildDoesntReadIsRefusedBeforeAnythingIsDecoded() {
        Fake fake = new Fake(null, (i, d) -> MONO);
        assertThrows(IllegalArgumentException.class,
                () -> offered(fake).decode(new byte[4], DecodeOptions.DEFAULT.withContainers("mp4")));
        assertTrue(fake.asked.isEmpty());
    }

    @Test
    void tooMuchInputIsRefusedBeforeItWaits() {
        Fake fake = new Fake(null, (i, d) -> MONO);
        var e = assertThrows(AudioDecodeException.class,
                () -> offered(fake).decode(new byte[11], DecodeOptions.DEFAULT.withMaxInputBytes(10)));
        assertEquals(AudioDecodeException.Reason.TOO_LARGE, e.reason());
        assertEquals("the input is 11 bytes, over its limit of 10", e.getMessage());   // as fornax-av says it
        assertTrue(fake.asked.isEmpty());
    }

    @Test
    void oneChannelComesAsItIsAndTwoInterleaved() {
        Audio stereo = new Audio(new float[] {1, 2}, new float[] {3, 4}, 8000);
        DecodedAudio mono = PluginAudio.decoded(MONO, 1);
        assertEquals(1, mono.channels());
        assertArrayEquals(new float[] {0.1f, 0.2f, 0.3f}, mono.samples());
        DecodedAudio two = PluginAudio.decoded(stereo, 2);
        assertEquals(2, two.channels());
        assertArrayEquals(new float[] {1, 3, 2, 4}, two.samples());
        assertEquals(8000, two.sampleRate());
        // the input's own: a mono input (the same samples on both sides) stays mono, two channels stay two
        assertEquals(1, PluginAudio.decoded(MONO, 0).channels());
        assertEquals(2, PluginAudio.decoded(stereo, 0).channels());
    }

    @Test
    void theWaitForTheDecodesBeforeItCountsTowardItsTimeLimit() throws Exception {
        Fake fake = new Fake(null, (i, d) -> MONO);
        PluginAudio audio = new PluginAudio(() -> fake);
        AudioDecoder d = audio.decoder().orElseThrow();
        CountDownLatch held = new CountDownLatch(1), done = new CountDownLatch(1);
        Thread other = Thread.ofVirtual().start(() -> {   // another plugin's decode, running long
            audio.queue.lock();
            held.countDown();
            try { done.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { audio.queue.unlock(); }
        });
        held.await();
        long t0 = System.nanoTime();
        var e = assertThrows(AudioDecodeException.class,
                () -> d.decode(new byte[4], DecodeOptions.DEFAULT.withTimeLimit(Duration.ofMillis(200))));
        assertEquals(AudioDecodeException.Reason.TIMED_OUT, e.reason());
        assertTrue(System.nanoTime() - t0 < Duration.ofSeconds(5).toNanos(), "it waited past its limit");
        assertTrue(fake.asked.isEmpty(), "nothing was decoded");
        done.countDown();
        other.join();
        // with the queue free, a decode is given what is left of its limit, never more
        d.decode(new byte[4], DecodeOptions.DEFAULT.withTimeLimit(Duration.ofSeconds(2)));
        assertTrue(fake.asked.getFirst().timeLimit().compareTo(Duration.ofSeconds(2)) <= 0);
    }

    @Test
    void aTimeLimitTooLongForNanosecondsIsTheLongestOne() {
        Fake fake = new Fake(null, (i, d) -> MONO);
        DecodedAudio out = offered(fake).decode(new byte[4], DecodeOptions.DEFAULT.withTimeLimit(Duration.ofSeconds(Long.MAX_VALUE)));
        assertEquals(1, out.channels());
        assertTrue(fake.asked.getFirst().timeLimit().compareTo(Duration.ofDays(365)) > 0, fake.asked.getFirst().timeLimit().toString());
    }

    @Test
    void anInterruptedWaitDecodesNothingAndKeepsTheInterrupt() throws Exception {
        Fake fake = new Fake(null, (i, d) -> MONO);
        PluginAudio audio = new PluginAudio(() -> fake);
        AudioDecoder d = audio.decoder().orElseThrow();
        Thread.currentThread().interrupt();
        try {
            var e = assertThrows(AudioDecodeException.class, () -> d.decode(new byte[4]));
            assertEquals(AudioDecodeException.Reason.TIMED_OUT, e.reason());
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt was lost");
        } finally {
            Thread.interrupted();
        }
        assertTrue(fake.asked.isEmpty());
        assertFalse(audio.queue.isLocked(), "the queue was left locked");
        d.decode(new byte[4]);   // and the next call goes ahead
        assertEquals(1, fake.asked.size());
    }

    @Test
    void theQueueIsFreedWhateverTheDecodeEndsIn() {
        Fake crashing = new Fake(null, (i, d) -> { throw new AvException(AvException.Reason.DECODER_CRASHED, "exit 139"); });
        PluginAudio audio = new PluginAudio(() -> crashing);
        AudioDecoder d = audio.decoder().orElseThrow();
        assertEquals(AudioDecodeException.Reason.DECODER_CRASHED, assertThrows(AudioDecodeException.class, () -> d.decode(new byte[4])).reason());
        assertFalse(audio.queue.isLocked());
        Fake backlogged = new Fake(null, (i, o) -> { throw new AvException(AvException.Reason.BACKLOGGED, "full"); });
        PluginAudio other = new PluginAudio(() -> backlogged);
        assertThrows(IllegalStateException.class, () -> other.decoder().orElseThrow().decode(new byte[4]));
        assertFalse(other.queue.isLocked());
        audio.close();
        assertThrows(IllegalStateException.class, () -> d.decode(new byte[4]));
        assertFalse(audio.queue.isLocked());
    }

    @Test
    void asForTheInputsOwnChannelsTwoTheSameComeAsOne() {
        // fornax-av's Audio has two sides whatever the input, so a stereo input whose two channels are the same reads as mono
        float[] same = {0.5f, -0.5f};
        DecodedAudio out = PluginAudio.decoded(new Audio(same, same.clone(), 8000), 0);
        assertEquals(1, out.channels());
        assertArrayEquals(same, out.samples());
        assertEquals(2, PluginAudio.decoded(new Audio(same, same.clone(), 8000), 2).channels(), "asked for two, it gets two");
    }

    @Test
    void eachRefusalOfAWholeInputKeepsItsReason() {
        for (AvException.Reason r : AvException.Reason.values()) {
            if (r == AvException.Reason.BACKLOGGED) {
                assertThrows(IllegalStateException.class, () -> PluginAudio.mapped(new AvException(r, "x")));
                continue;
            }
            AudioDecodeException e = PluginAudio.mapped(new AvException(r, "the build reads mp3, ogg"));
            assertEquals(r.name(), e.reason().name());
            assertEquals("the build reads mp3, ogg", e.getMessage());
            assertInstanceOf(AvException.class, e.getCause());
        }
        Fake fake = new Fake(null, (i, d) -> { throw new AvException(AvException.Reason.CORRUPT, "invalid data"); });
        var e = assertThrows(AudioDecodeException.class, () -> offered(fake).decode(new byte[4]));
        assertEquals(AudioDecodeException.Reason.CORRUPT, e.reason());
        assertFalse(offered(new Fake(null, (i, d) -> MONO)).containers().isEmpty());
    }
}
