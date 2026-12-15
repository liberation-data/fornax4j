package org.fornax4j.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import org.fornax4j.api.plugin.AudioDecodeException;
import org.fornax4j.api.plugin.AudioDecoder;
import org.fornax4j.api.plugin.DecodeOptions;
import org.fornax4j.api.plugin.DecodedAudio;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/** The decoder plugins are given, decoding in fornax-av's real, confined worker: on Linux, with this machine's ffmpeg jar. */
@EnabledOnOs(OS.LINUX)
class PluginAudioDecodeTest {

    private static byte[] fixture(String name) throws IOException {
        try (InputStream in = PluginAudioDecodeTest.class.getResourceAsStream("/org/fornax4j/av/" + name)) {
            if (in == null) throw new IllegalArgumentException("no fixture " + name);
            return in.readAllBytes();
        }
    }

    @Test
    void aPluginDecodesOggOpusToSpeechRateMonoAndIsToldWhyItCantDecodeAnMp4() throws IOException {
        assumeTrue(Boolean.getBoolean("fornax.av.bundled"), "no fornax-ffmpeg jar for this machine: build it with native/ffmpeg/build.sh");
        try (PluginAudio audio = new PluginAudio(line -> {})) {
            AudioDecoder d = audio.decoder().orElseThrow(() -> new AssertionError("this Linux machine has ffmpeg's jar but no decoder"));
            DecodedAudio out = d.decode(fixture("tone.ogg"), DecodeOptions.DEFAULT.withSampleRate(16000).withChannels(1));
            assertEquals(16000, out.sampleRate());
            assertEquals(1, out.channels());
            assertTrue(out.seconds() > 0.5, "decoded " + out.seconds() + " s");
            assertTrue(d.containers().contains("ogg") && d.codecs().contains("opus"), d.containers() + " " + d.codecs());
            var e = assertThrows(AudioDecodeException.class, () -> d.decode(fixture("tone.m4a")));
            assertEquals(AudioDecodeException.Reason.UNSUPPORTED_FORMAT, e.reason());
            var only = assertThrows(AudioDecodeException.class, () -> d.decode(fixture("tone.ogg"), DecodeOptions.DEFAULT.withContainers("mp3")));
            assertEquals(AudioDecodeException.Reason.UNSUPPORTED_FORMAT, only.reason());
            // past its bound of samples out, refused rather than held in the server's heap
            var big = assertThrows(AudioDecodeException.class, () -> d.decode(fixture("tone.ogg"), DecodeOptions.DEFAULT.withMaxDecodedBytes(4096)));
            assertEquals(AudioDecodeException.Reason.TOO_LARGE, big.reason());
        }
    }
}
