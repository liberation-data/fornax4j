package org.fornax4j.server;

import org.fornax4j.Audio;
import org.fornax4j.api.Capability;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Stopper;

import java.util.List;

/**
 * The smallest request of each kind, run once on a model just loaded so that the first client's request doesn't pay the
 * engine's first-run costs: {@code fornax server --warm-up} ({@link ProviderEngines#warmUp}, #1001).
 */
final class WarmUp {
    /** A second of silence at 16 kHz, what the transcription engines take, so nothing is resampled first. */
    private static final int RATE = 16_000;
    /** A one-token chat: the route's request, as the chat route hands it to the engine. */
    static final String CHAT = "{\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}], \"max_tokens\": 1}";

    private WarmUp() {}

    /**
     * Runs the smallest request of its kind on the model {@code id}, for {@code use}, through {@code engines}, the
     * server's own, as its routes do: a one-token chat, one text embedded, one document ranked, a second of silence
     * transcribed, a short sentence spoken, one 1024 x 1024 image drawn in one step (if {@code draws}: an image set
     * that needs no image to edit). Returns false, having run nothing, for a kind it has no small request for
     * ({@link #none}).
     *
     * @throws RuntimeException as the call throws
     */
    static boolean run(Engines engines, String id, Capability use, boolean draws) {
        switch (use) {
            case CHAT -> engines.chat(id, CHAT, false, false, null, new Stopper(), LoadListener.NONE);
            case EMBEDDING -> engines.embed(id, List.of("warm-up"));
            case RERANK -> engines.rerank(id, "warm-up", List.of("warm-up"));
            case TRANSCRIPTION -> engines.transcribe(id, Audio.ofMono(new float[RATE], RATE), null, null);
            case SPEECH -> engines.speak(id, "Hi.", null, 0);
            case IMAGE -> {
                if (!draws) return false;
                engines.images(id, new Engines.ImageJob("a dot", 1024, 1024, 1, null, 0, 1));
            }
            default -> { return false; }
        }
        return true;
    }

    /** Why a model of this kind, for which {@link #run} runs nothing, gets no warm-up: for the log. */
    static String none(Capability use) {
        return switch (use) {
            case IMAGE -> "an image edit needs an image to edit";
            case SONG -> "a song's smallest request is a whole song";
            case VIDEO -> "a video's smallest request is a whole clip";
            case STEMS -> "stem separation needs a song to split";
            case DETECTION -> "a detector needs an image, and what to look for";
            default -> "no small request of its kind";
        };
    }
}
