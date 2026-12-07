package org.liberationdata.fornax.server;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.internal.Requests;

import java.io.IOException;
import java.util.Map;

/**
 * A multipart audio request as OpenAI's audio routes take one, {@code /v1/audio/transcriptions} and
 * {@code /v1/audio/stems} here: its {@code file}, a WAV; its {@code model}, else the route's default; and its other
 * fields by name. One place, so that the two routes refuse a request the same way: the same 400s for a body that isn't
 * multipart, a file or model missing, and a file that isn't a WAV or has a sample rate no recording has. The body's
 * size is the server's to check as it reads it (a 413), before it is parsed here.
 *
 * @param file  the {@code file} part
 * @param model the {@code model} field, stripped, or the route's default when it is missing or blank
 * @param parts every part, by name
 */
record AudioForm(Multipart.Part file, String model, Map<String, Multipart.Part> parts) {
    /** The sample rates a WAV may have: telephone audio's to studio audio's, as fornax-api's clients check. */
    static final int MIN_SAMPLE_RATE = Requests.MIN_SAMPLE_RATE, MAX_SAMPLE_RATE = Requests.MAX_SAMPLE_RATE;

    /**
     * The form in a request's body.
     *
     * @param defaultModel the route's model for a request that names none, or null for none
     * @throws ApiError a 400: a body that isn't {@code multipart/form-data} ({@link Multipart#parse}), or no
     *                  {@code file}, or no {@code model} and no default
     */
    static AudioForm parse(String contentType, byte[] body, String defaultModel) {
        var parts = Multipart.parse(contentType, body);
        var file = parts.get("file");
        if (file == null) throw ApiError.badRequest("file is required (a WAV)", "file");
        String model = parts.containsKey("model") && !parts.get("model").text().isBlank() ? parts.get("model").text().strip()
                : defaultModel;
        if (model == null) throw ApiError.badRequest("model is required", "model");
        return new AudioForm(file, model, parts);
    }

    /** A field's text, stripped; {@code otherwise} when it is missing. */
    String field(String name, String otherwise) {
        var p = parts.get(name);
        return p == null ? otherwise : p.text().strip();
    }

    /** A field's text as it was sent, or null when it is missing or blank: an optional one. */
    String given(String name) {
        var p = parts.get(name);
        return p == null || p.text().isBlank() ? null : p.text();
    }

    /**
     * The file, decoded. Its sample rate sizes the work, as the engines resample it (whisper to 16 kHz, HTDemucs to
     * 44.1 kHz): a header saying 1 Hz would be 16000 times the samples. Decoded as floats for two channels, a WAV is up
     * to 8 times its size, so the routes decode one at a time.
     *
     * @throws ApiError a 400 on {@code file}: not a WAV, or a rate outside {@link #MIN_SAMPLE_RATE} to {@link #MAX_SAMPLE_RATE}
     */
    Audio audio() {
        Audio audio;
        try { audio = Audio.readWav(file.bytes()); }
        catch (IOException | RuntimeException e) {
            throw ApiError.badRequest("file must be a WAV (" + e.getMessage() + "); convert other formats first, e.g. ffmpeg -i in.mp3 in.wav", "file");
        }
        if (audio.sampleRate() < MIN_SAMPLE_RATE || audio.sampleRate() > MAX_SAMPLE_RATE)
            throw ApiError.badRequest("file's sample rate must be from " + MIN_SAMPLE_RATE + " to " + MAX_SAMPLE_RATE + " Hz, not "
                    + audio.sampleRate(), "file");
        return audio;
    }
}
