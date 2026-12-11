package org.liberationdata.fornax.tts;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Speaker;
import org.liberationdata.fornax.api.SpeechChunk;
import org.liberationdata.fornax.api.internal.SpeechPieces;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Kokoro's speech streamed in-process through fornax-api ({@code Speaker.speakAsync}, #680), as a conversation's reply
 * is: a sentence at a time, the long first one cut at a clause. Runs when Kokoro is in the Hugging Face cache and the
 * native library is built; skipped otherwise. It runs the model on the GPU.
 *
 * <p>It logs how long the first chunk took, on a model already loaded, as a conversation's are; it holds it to the
 * target (200 ms) only with {@code -Dfornax.gpu=true} (or {@code -Pfornax.gpu=true}), on a machine whose GPU is free:
 * on a CPU, or a GPU shared with other work, it is only logged.
 */
class StreamedSpeechIT {
    /** The first chunk's target, in milliseconds: held to only on a free GPU ({@code fornax.gpu}). */
    static final long FIRST_CHUNK_TARGET_MS = 200;
    static final String REPLY = "Thanks for calling, and I can certainly help you with that booking this afternoon, "
            + "so bear with me for a moment. I've found your reservation. Would you like the earlier table?";

    @Test
    void theFirstWordsComeWhileTheRestIsMade() throws Exception {
        assumeTrue(TtsModel.Weights.KOKORO.downloaded(), "Kokoro not downloaded: " + TtsModel.Weights.KOKORO.downloadCommand());
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            Speaker kokoro = fornax.speaker("kokoro");
            kokoro.speak("Hello.");   // loaded first: the first chunk is timed as a conversation's are, on a loaded model
            List<SpeechChunk> chunks = new CopyOnWriteArrayList<>();
            AtomicLong first = new AtomicLong();
            long start = System.nanoTime();
            kokoro.speakAsync(REPLY, "af_heart", 0, 0, c -> {
                first.compareAndSet(0, System.nanoTime());
                chunks.add(c);
            }).get(2, TimeUnit.MINUTES);
            long all = System.nanoTime();
            long firstMs = TimeUnit.NANOSECONDS.toMillis(first.get() - start);
            double seconds = chunks.stream().mapToDouble(SpeechChunk::seconds).sum();
            System.out.printf(Locale.ROOT, "[speak] first chunk %d ms (\"%s\"), all %d chunks %d ms, %.1f s of speech%n",
                    firstMs, chunks.getFirst().text(), chunks.size(), TimeUnit.NANOSECONDS.toMillis(all - start), seconds);

            assertEquals(SpeechPieces.of(REPLY), chunks.stream().map(SpeechChunk::text).toList(), "a chunk a piece, in order");
            assertTrue(chunks.size() >= 3, "the long first sentence cut at its clause: " + chunks.size() + " chunks");
            for (SpeechChunk c : chunks) {
                assertEquals(24000, c.sampleRate());
                assertTrue(TtsModelIT.rms(c.samples()) > 0.01, "speech, not silence: \"" + c.text() + "\"");
            }
            if (Boolean.getBoolean("fornax.gpu"))
                assertTrue(firstMs <= FIRST_CHUNK_TARGET_MS, "first chunk " + firstMs + " ms, target " + FIRST_CHUNK_TARGET_MS);
        }
    }
}
