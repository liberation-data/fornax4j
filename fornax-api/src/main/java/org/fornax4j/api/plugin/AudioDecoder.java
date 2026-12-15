package org.fornax4j.api.plugin;

import java.util.Set;

/**
 * Compressed audio to PCM, decoded by the server for its plugins ({@link PluginContext#audioDecoder}): MP3, Ogg Opus
 * and Vorbis, FLAC, WebM and WAV, as {@link #containers} and {@link #codecs} list them. The server decodes in a confined
 * worker process of its own, with FFmpeg's LGPL libraries (fornax-av), never in its own process or the plugin's.
 *
 * <p>The server has one such worker, shared by all its plugins: calls queue and run one at a time, and the time a call
 * waits for the ones before it counts toward its {@link DecodeOptions#timeLimit()}, so a call never waits longer than
 * its own limit. A decode that crashes the worker fails with {@link AudioDecodeException.Reason#DECODER_CRASHED}, and
 * the next call starts a new worker. The worker's memory is its own, outside the server's model budget; the PCM a call
 * returns is in the server's heap, bounded by {@link DecodeOptions#maxDecodedBytes()} (and up to about four times that
 * while the one call under way decodes).
 *
 * <p>The server owns it: a plugin neither opens nor closes it, and it ends when the server stops.
 */
public interface AudioDecoder {

    /**
     * Decodes {@code input}, a whole file's bytes, to PCM as {@code options} asks, within its limits.
     *
     * @throws AudioDecodeException when it can't, saying why ({@link AudioDecodeException#reason()}); its message never
     *                              quotes the input
     * @throws IllegalArgumentException when {@code options} names a container or codec the build doesn't read
     * @throws IllegalStateException     when the server is stopping, or has stopped: its decoder is closed
     */
    DecodedAudio decode(byte[] input, DecodeOptions options);

    /** Decodes {@code input} with {@link DecodeOptions#DEFAULT}. */
    default DecodedAudio decode(byte[] input) { return decode(input, DecodeOptions.DEFAULT); }

    /** The containers the server's build reads ({@code mp3}, {@code ogg}, {@code flac}, {@code matroska}, {@code wav}...). */
    Set<String> containers();

    /** The codecs the server's build decodes ({@code mp3}, {@code opus}, {@code vorbis}, {@code flac}, {@code pcm_s16le}...). */
    Set<String> codecs();
}
