package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * How soon a chat stopped while it reads a long prompt returns (#1098): the stop is seen between ubatches (512 tokens),
 * not batches (2,048). gpt-oss-20b, Qwen3 4B and Qwen3 0.6B, each that is downloaded, a prompt of about 25,000 tokens, stopped
 * partway through its read (1.5 s in for gpt-oss, 2 s for Qwen3 4B, 0.8 s for 0.6B), three times, each prompt new so that nothing of it
 * is kept. Timed to the moment the engine's call returns (the model thread's own call, so the model and its GPU are
 * free then). The times are printed; the bound held is loose (2 s), as a GPU shared with other work (an image job, run
 * beside it to measure that) is slower.
 */
@Models({"gpt-oss-20b", "qwen3-4b", "qwen3-0.6b"})
class PromptStopLatencyIT {
    static final String[][] MODELS = {{"ggml-org/gpt-oss-20b-GGUF", "gpt-oss-20b-MXFP4.gguf", "1500"},
            {LlamaCloseIT.REPO, LlamaCloseIT.FILE, "2000"}, {BatchedLlamaIT.REPO, BatchedLlamaIT.FILE, "800"}};

    static String prompt(int trial) {
        StringBuilder b = new StringBuilder("Trial " + trial + ".\n");
        for (int i = 0; i < 1_700; i++)
            b.append("The kiln at dusk held brick number ").append(i).append(" while the river ran past.\n");
        return b.append("Summarise all of the above in one word.").toString();
    }

    @Test
    void aStopDuringALongPromptReadReturnsWithinAUbatch() throws Exception {
        int ran = 0;
        String only = System.getenv("FORNAX_STOP_LATENCY_ONLY");   // a file name's part: that model alone (a small machine)
        for (String[] m : MODELS) {
            if (only != null && !m[1].contains(only)) continue;
            String path = PromptReuseIT.cached(m[0], m[1]);
            if (path == null) continue;
            measure(path, m[1], Long.parseLong(m[2]));
            ran++;
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(ran > 0, "no model downloaded");
    }

    static void measure(String path, String name, long stopAfterMillis) throws Exception {
        try (LlamaModel model = new LlamaModel(path, -1, 32_768)) {
            model.chatJson(org.fornax4j.api.internal.Json.write(Map.of("messages", List.of(Map.of("role", "user",
                    "content", "Hi")), "max_tokens", 2)), null);   // warm
            // one read whole, for the record: what a ubatch at a time costs the read
            String whole = org.fornax4j.api.internal.Json.write(Map.of("messages", List.of(Map.of("role", "user",
                    "content", prompt(-1))), "max_tokens", 1, "temperature", 0, "enable_thinking", false));
            long r0 = System.nanoTime();
            model.chatJson(whole, null);
            System.out.printf("[stop] %s: a whole read took %.2f s%n", name, (System.nanoTime() - r0) / 1e9);
            List<Double> took = new ArrayList<>();
            for (int trial = 0; trial < 3; trial++) {
                String req = org.fornax4j.api.internal.Json.write(Map.of("messages", List.of(Map.of("role", "user",
                        "content", prompt(trial))), "max_tokens", 2000, "temperature", 0, "enable_thinking", false));
                long t0 = System.nanoTime();
                var reply = CompletableFuture.supplyAsync(() -> model.chatJson(req, null));
                Thread.sleep(stopAfterMillis);
                assertFalse(reply.isDone(), "still reading its prompt");
                long stopped = System.nanoTime();
                model.cancel();
                String json = reply.get(60, TimeUnit.SECONDS);   // chatJson returns as the engine's call does
                long returned = System.nanoTime();
                took.add((returned - stopped) / 1e9);
                System.out.printf("[stop] %s trial %d: returned %.3f s after the stop (%.2f s in); %s%n", name, trial,
                        (returned - stopped) / 1e9, (stopped - t0) / 1e9, Json.get(Json.parse(json), "usage"));
                assertEquals(0, ((Number) Json.get(Json.parse(json), "usage", "completion_tokens")).intValue());
            }
            System.out.printf("[stop] %s, a ~25K-token prompt: returned after %s s%n", name, took);
            for (double t : took) assertTrue(t < 2.0, took.toString());
        }
    }
}
