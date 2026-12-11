package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Ranking;
import org.liberationdata.fornax.hub.GgufHeader;
import org.liberationdata.fornax.llama.LlamaModel.Weights;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The catalogue's reranker, {@code qwen3-reranker-0.6b} (#745), loaded by that name through {@code Fornax.open()}, as
 * an application and a server's {@code "model"} name it, and checked against Qwen3-Reranker 0.6B's own scores
 * (transformers on the original weights, Qwen's recipe: the fixture rerank/qwen3-reranker-0.6b.txt says how). Run when
 * its file at the commit it is pinned to is in the Hugging Face cache and the native library is built; skipped
 * otherwise. It prints each score against the reference's.
 *
 * <p>The two scales are the same, so nothing is converted: llama.cpp's rank pooling with the GGUF's classifier head
 * gives sigmoid(yes - no) from the last token's "yes" and "no" logits, which is the softmax over the two that Qwen's
 * recipe takes, P(yes). The scores are compared as probabilities, and, for the decided documents (near 0 or 1, where a
 * probability hides how sure the model is), as log-odds, ln(p / (1 - p)), the yes - no logit difference itself.
 */
class RerankerByNameIT {

    static final Weights W = Weights.QWEN3_RERANKER_0_6B;
    static final String NAME = "qwen3-reranker-0.6b";

    /** The fixture: the query, the instruction its scores were made with, and each document with its score. */
    record Reference(String query, String instruct, List<String> documents, List<Double> scores) {}

    static Reference reference() throws IOException {
        var in = RerankerByNameIT.class.getResourceAsStream("/rerank/" + NAME + ".txt");
        assertNotNull(in, "missing fixture");
        String query = null, instruct = null;
        List<String> documents = new ArrayList<>();
        List<Double> scores = new ArrayList<>();
        try (var r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) {
                if (line.startsWith("#") || line.isBlank()) continue;
                String[] parts = line.split("\t", 2);
                switch (parts[0]) {
                    case "query" -> query = parts[1];
                    case "instruct" -> instruct = parts[1];
                    default -> {
                        scores.add(Double.parseDouble(parts[0]));
                        documents.add(parts[1]);
                    }
                }
            }
        }
        return new Reference(query, instruct, documents, scores);
    }

    static double logOdds(double p) { return Math.log(p / (1 - p)); }

    @Test
    void ranksAsQwensOwnScoresByItsCatalogueName() throws IOException {
        assumeTrue(W.downloaded(), NAME + " at its pinned commit isn't downloaded: " + W.downloadCommand());
        Reference ref = reference();
        // the instruction Fornax4j asks with is the GGUF's own rerank template's, the one the reference was scored with
        String template = GgufHeader.read(Path.of(W.model())).entrySet().stream()
                .filter(e -> e.getKey().startsWith("tokenizer.chat_template") && e.getKey().contains("rerank"))
                .map(e -> String.valueOf(e.getValue())).findFirst().orElse("");
        assertTrue(template.contains("<Instruct>: " + ref.instruct() + "\n"), "the GGUF's rerank template: " + template);
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            Ranking ranking = fornax.reranker(NAME).rerank(ref.query(), ref.documents());
            assertEquals(ref.documents().size(), ranking.scores().size());
            assertEquals(2, ranking.scores().getFirst().index(), "the quantum computing document first: " + ranking);
            for (Ranking.Score s : ranking.scores()) {
                double want = ref.scores().get(s.index()), got = s.score();
                System.out.printf("%s, transformers parity, doc %d: fornax %.6f (log-odds %.2f), reference %.6f (%.2f)%n",
                        NAME, s.index(), got, logOdds(got), want, logOdds(want));
                assertEquals(want, got, 0.01, "doc " + s.index());
                assertEquals(logOdds(want), logOdds(got), 1.0, "doc " + s.index() + "'s log-odds");
            }
        }
    }
}
