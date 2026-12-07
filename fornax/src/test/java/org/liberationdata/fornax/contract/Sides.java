package org.liberationdata.fornax.contract;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.server.FornaxServer;
import org.liberationdata.fornax.tts.TtsModel;
import org.liberationdata.fornax.whisper.WhisperModel;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The two sides the contract runs on, and its models: the smallest the existing integration tests use, each skipped
 * (an assumption) unless it is in the Hugging Face cache, as nothing here downloads.
 */
final class Sides {
    private Sides() {}

    static final String CHAT = "qwen3-4b";
    /** The smallest catalogue vision model, for a chat that shows the model an image. */
    static final String VISION = "qwen3-vl-4b";
    static final String EMBEDDING = "qwen3-embedding-0.6b";
    static final String TRANSCRIPTION = "whisper-base.en";
    /** The smallest catalogue image set (4B, fp8), run tiny in the contract so that it runs on a CPU. */
    static final String IMAGE = "flux2-klein";
    static final String SPEECH = "kokoro";

    /** What the transcription contract's audio says ({@link #speech}), as {@link TranscriberContract#words} reads it. */
    static final String SPOKEN = "speech becomes text with a time for every word";

    static void assumeDownloaded(String model) {
        switch (model) {
            case CHAT -> assumeTrue(LlamaModel.Weights.QWEN3_4B.downloaded(), "not downloaded: " + LlamaModel.Weights.QWEN3_4B.downloadCommand());
            case VISION -> assumeTrue(LlamaModel.Weights.QWEN3_VL_4B.downloaded(),
                    "not downloaded: " + LlamaModel.Weights.QWEN3_VL_4B.downloadCommand());
            case EMBEDDING -> assumeTrue(LlamaModel.Weights.QWEN3_EMBEDDING_0_6B.downloaded(),
                    "not downloaded: " + LlamaModel.Weights.QWEN3_EMBEDDING_0_6B.downloadCommand());
            case TRANSCRIPTION -> {
                assumeTrue(WhisperModel.Weights.BASE_EN.downloaded(), "not downloaded: " + WhisperModel.Weights.BASE_EN.downloadCommand());
                assumeTrue(TtsModel.Weights.KOKORO.downloaded(), "Kokoro, which speaks the audio, not downloaded: "
                        + TtsModel.Weights.KOKORO.downloadCommand());
            }
            case IMAGE, SPEECH -> assumeTrue(FornaxHub.standard().status(ModelCatalog.require(model)).available(),
                    "not downloaded: fornax pull " + model);
            default -> throw new IllegalArgumentException(model);
        }
    }

    /** Every model in this process, through the engine modules' providers. */
    static Fornax inProcess() { return Fornax.open(FornaxConfig.local()); }

    /**
     * A Fornax4j Server in this process on a free port, started with the model (loaded now), as a test's fixture. Its
     * budget holds the largest of them, {@link #IMAGE} (11.6 GB): a load over the budget is refused where the machine
     * can't keep its free-memory floor beside it, as on a 32 GB Mac, so a fixture's model must fit within it.
     */
    static FornaxServer server(String model) throws Exception {
        return FornaxServer.builder().port(0).model(model).budgetBytes(16L << 30).log(s -> {}).build().start();
    }

    /** Every model on that server, through fornax-api's client. */
    static Fornax client(FornaxServer server) {
        return Fornax.open(FornaxConfig.builder().server(URI.create("http://127.0.0.1:" + server.port())).build());
    }

    private static Audio speech;

    /** {@link #SPOKEN}, said by Kokoro at its own rate (24 kHz): made once, in-process, for both sides. */
    static synchronized Audio speech() {
        if (speech == null) {
            try (var tts = new TtsModel(TtsModel.Weights.KOKORO)) {
                speech = tts.speak("Speech becomes text, with a time for every word.", "af_heart");
            }
        }
        return speech;
    }

    /**
     * What each side gave for the same request, by what was asked: the second side to run checks it gave the same, so
     * the suite pins that in-process and remote are alike, not only that each does the contract. The ITs run one after
     * another in one JVM, so the first to run records, and the other compares.
     */
    static final Map<String, Object> GIVEN = new ConcurrentHashMap<>();
}
