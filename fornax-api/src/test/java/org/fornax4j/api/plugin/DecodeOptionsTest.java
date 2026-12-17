package org.fornax4j.api.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.fornax4j.api.Fornax;
import org.junit.jupiter.api.Test;

class DecodeOptionsTest {

    @Test
    void theDefaultKeepsTheInputsRateAndChannelsWithinItsBounds() {
        DecodeOptions d = DecodeOptions.DEFAULT;
        assertEquals(0, d.sampleRate());
        assertEquals(0, d.channels());
        assertEquals(Duration.ofMinutes(30), d.maxDuration());
        assertEquals(Duration.ofSeconds(60), d.timeLimit());
        assertEquals(100L << 20, d.maxInputBytes());
        assertEquals(128L << 20, d.maxDecodedBytes());
        assertTrue(d.containers().isEmpty() && d.codecs().isEmpty());
    }

    @Test
    void eachWithChangesItsOwnFieldAlone() {
        DecodeOptions d = DecodeOptions.DEFAULT.withSampleRate(16000).withChannels(1).withMaxDuration(Duration.ofMinutes(5))
                .withTimeLimit(Duration.ofSeconds(20)).withMaxInputBytes(10).withMaxDecodedBytes(20)
                .withContainers("ogg", "mp3").withCodecs("opus");
        assertEquals(new DecodeOptions(16000, 1, Duration.ofMinutes(5), Duration.ofSeconds(20), 10, 20,
                Set.of("ogg", "mp3"), Set.of("opus")), d);
    }

    @Test
    void refusesWhatNoDecodeCouldKeepTo() {
        assertThrows(IllegalArgumentException.class, () -> DecodeOptions.DEFAULT.withSampleRate(999));
        assertThrows(IllegalArgumentException.class, () -> DecodeOptions.DEFAULT.withSampleRate(768_001));
        assertThrows(IllegalArgumentException.class, () -> DecodeOptions.DEFAULT.withChannels(3));
        assertThrows(IllegalArgumentException.class, () -> DecodeOptions.DEFAULT.withChannels(-1));
        assertThrows(IllegalArgumentException.class, () -> DecodeOptions.DEFAULT.withTimeLimit(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> DecodeOptions.DEFAULT.withMaxDuration(Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> DecodeOptions.DEFAULT.withMaxInputBytes(0));
        assertThrows(IllegalArgumentException.class, () -> DecodeOptions.DEFAULT.withMaxDecodedBytes(0));
        assertThrows(NullPointerException.class, () -> DecodeOptions.DEFAULT.withTimeLimit(null));
    }

    @Test
    void decodedAudioCountsFramesNotSamples() {
        assertEquals(0.5, new DecodedAudio(new float[16000], 16000, 2).seconds(), 1e-9);
        assertEquals(1.0, new DecodedAudio(new float[16000], 16000, 1).seconds(), 1e-9);
        assertThrows(IllegalArgumentException.class, () -> new DecodedAudio(new float[3], 16000, 2));
        assertThrows(IllegalArgumentException.class, () -> new DecodedAudio(new float[4], 16000, 3));
        assertThrows(IllegalArgumentException.class, () -> new DecodedAudio(new float[4], 0, 1));
    }

    @Test
    void aServerOlderThanTheDecoderOffersNone() {
        PluginContext old = new PluginContext() {
            @Override public Fornax fornax() { return null; }
            @Override public Map<String, String> config() { return Map.of(); }
            @Override public System.Logger log() { return null; }
            @Override public PluginAuth auth() { return null; }
            @Override public InetSocketAddress listenAddress() { return null; }
            @Override public PluginGuard guard() { return null; }
        };
        assertTrue(old.audioDecoder().isEmpty());
    }

    @Test
    void anExceptionSaysWhy() {
        var e = new AudioDecodeException(AudioDecodeException.Reason.CORRUPT, "invalid data");
        assertEquals(AudioDecodeException.Reason.CORRUPT, e.reason());
        assertThrows(NullPointerException.class, () -> new AudioDecodeException(null, "x"));
    }
}
