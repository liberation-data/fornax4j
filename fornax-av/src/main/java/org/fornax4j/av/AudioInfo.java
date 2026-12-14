package org.fornax4j.av;

import java.time.Duration;
import java.util.Optional;

/**
 * What {@link AudioDecoder#probe} read from an input's headers, without decoding it.
 *
 * @param container  the demuxer's name, as ffmpeg's configure names it ({@code matroska} for WebM too)
 * @param codec      the audio codec's name ({@code opus}, {@code pcm_mulaw})
 * @param channels   its channel count
 * @param sampleRate its sample rate, in Hz
 * @param durationMicros the duration its container gives, in microseconds, or -1 when it gives none (a live stream)
 */
public record AudioInfo(String container, String codec, int channels, int sampleRate, long durationMicros) {
    /** The duration its container gives, if it gives one: the container's word, which decoding may not bear out. */
    public Optional<Duration> duration() {
        return durationMicros < 0 ? Optional.empty() : Optional.of(Duration.ofNanos(Math.multiplyExact(durationMicros, 1000L)));
    }
}
