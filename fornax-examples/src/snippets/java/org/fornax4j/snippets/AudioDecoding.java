package org.fornax4j.snippets;

// --8<-- [start:decode]
import org.fornax4j.Audio;
import org.fornax4j.av.AudioDecoder;
import org.fornax4j.av.AvException;
import org.fornax4j.av.Channels;
import org.fornax4j.av.Decode;
// --8<-- [end:decode]
// --8<-- [start:stream]
import org.fornax4j.av.PushDecoder;
// --8<-- [end:stream]
// --8<-- [start:options]
import org.fornax4j.Worker;
import org.fornax4j.av.Confinement;
// --8<-- [end:options]

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Consumer;

/** The snippets of website/src/content/docs/docs/guides/audio-decoding.md: compiled, never run. */
class AudioDecoding {
    void decode(byte[] upload, Path file) {
        // --8<-- [start:decode]
        try (var decoder = AudioDecoder.open()) {             // its worker process starts on the first decode
            Decode speech = Decode.DEFAULT.withSampleRate(16000).withChannels(Channels.MONO)
                    .withMaxDuration(Duration.ofMinutes(10)).withTimeLimit(Duration.ofSeconds(20));
            Audio a = decoder.decode(upload, speech);          // MP3, Ogg Opus or Vorbis, FLAC, WebM, WAV
            Audio b = decoder.decode(file, speech);            // read here, handed to the worker as bytes
            var info = decoder.probe(upload);                  // container, codec, channels, rate, duration
        } catch (AvException e) {
            switch (e.reason()) {
                case UNSUPPORTED_FORMAT -> { /* e.getMessage() names what the build reads */ }
                case CORRUPT, TOO_LONG, TOO_LARGE, TIMED_OUT, DECODER_CRASHED -> { /* refuse the upload */ }
            }
        }
        // --8<-- [end:decode]
    }

    void stream(AudioDecoder decoder, Iterable<ByteBuffer> chunks, Consumer<Audio> listener) {
        // --8<-- [start:stream]
        try (PushDecoder live = decoder.stream(Decode.DEFAULT.withSampleRate(16000).withChannels(Channels.MONO))) {
            for (ByteBuffer chunk : chunks) {                  // WebM/Opus from a browser's MediaRecorder, say
                live.feed(chunk);
                listener.accept(live.pull());                  // what has been decoded so far
            }
            listener.accept(live.finish());                    // the rest, at the stream's end
        }
        // --8<-- [end:stream]
    }

    void options() {
        // --8<-- [start:options]
        var decoder = AudioDecoder.open(Worker.Options.DEFAULT.withJvmArgs("-Xmx512m"),
                Confinement.DEFAULT.withNativeMemory(2L << 30)          // 2 GiB beyond what the worker starts with
                        .withStreamBudget(64L << 20)                 // unread input + unpulled PCM, across streams (default: an eighth of the heap)
                        .withWhenUnconfined(Confinement.Unconfined.WARN)); // decode on a kernel without Landlock, warning
        // --8<-- [end:options]
        decoder.close();
    }
}
