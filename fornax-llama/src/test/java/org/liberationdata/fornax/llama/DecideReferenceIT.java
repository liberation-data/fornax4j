package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.api.internal.Decisions;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Decide's logprobs against a reference: llama.cpp's own server (llama-server, built from the same patched llama.cpp)
 * scoring the same prompt on the same GGUF, a token at a time, from its {@code /completion} {@code n_probs}: the
 * label's tokens and then the end of the turn, each read off the logits after the prompt and the label's tokens before
 * it. Run where llama-server is running on this GGUF and {@code FORNAX_DECIDE_REFERENCE} names it
 * ({@code http://127.0.0.1:8080}); skipped otherwise. On the CPU backend both (and {@code FORNAX_ALLOW_CPU=true}), where
 * a batch's shape doesn't change the kernels, they agree within {@link #CPU_TOLERANCE}.
 */
class DecideReferenceIT {
    /** The most a label's logprob may differ from llama-server's on the CPU, in nats. */
    static final double CPU_TOLERANCE = 1e-3;
    static final HttpClient HTTP = HttpClient.newHttpClient();

    static Object post(String base, String path, Object body) throws Exception {
        var r = HTTP.send(HttpRequest.newBuilder(URI.create(base + path)).POST(HttpRequest.BodyPublishers.ofString(
                org.liberationdata.fornax.api.internal.Json.write(body))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), path + ": " + r.body());
        return Json.parse(r.body());
    }

    @SuppressWarnings("unchecked")
    static List<Long> tokens(String base, String text, boolean special) throws Exception {
        return (List<Long>) Json.get(post(base, "/tokenize", Map.of("content", text, "add_special", false, "parse_special", special)), "tokens");
    }

    /** The logprob llama-server gives token {@code want} after {@code prompt}: from its top 1000, else not there. */
    static double next(String base, List<Long> prompt, long want) throws Exception {
        Object r = post(base, "/completion", Map.of("prompt", prompt, "n_predict", 1, "n_probs", 1000, "cache_prompt", false,
                "temperature", 0, "post_sampling_probs", false));
        for (Object t : (List<?>) Json.get(r, "completion_probabilities", 0, "top_logprobs"))
            if (((Number) Json.get(t, "id")).longValue() == want) return ((Number) Json.get(t, "logprob")).doubleValue();
        return Double.NaN;
    }

    @Test
    void labelsScoreAsLlamaServerScoresThemTokenByToken() throws Exception {
        String base = System.getenv("FORNAX_DECIDE_REFERENCE");
        assumeTrue(base != null && !base.isBlank(), "set FORNAX_DECIDE_REFERENCE to a llama-server on " + BatchedLlamaIT.FILE);
        var p = HfCache.find(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE);
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE));

        String instruction = "Classify the user's issue.";
        List<String> labels = List.of("bug", "feature request", "question", "bug report");
        List<String> inputs = List.of("The app crashes when I click save.", "Please add a dark mode.", "How do I export to CSV?");
        String system = Decisions.system(null, instruction, labels);
        long end = tokens(base, "<|im_end|>", true).getFirst();   // Qwen3's end of turn

        try (LlamaModel model = new LlamaModel(p.get().toString(), -1, 2048)) {
            List<String> requests = new ArrayList<>();
            for (String in : inputs)
                requests.add("{\"messages\":[{\"role\":\"system\",\"content\":" + org.liberationdata.fornax.Json.quote(system)
                        + "},{\"role\":\"user\",\"content\":" + org.liberationdata.fornax.Json.quote(in) + "}]}");
            String req = "{\"shared_messages\":1,\"labels\":" + org.liberationdata.fornax.api.internal.Json.write(labels) + ",\"requests\":["
                    + String.join(",", requests) + "]}";
            List<?> decisions = (List<?>) Json.get(Json.parse(model.decideJson(req, List.of())), "decisions");

            double worst = 0;
            for (int i = 0; i < inputs.size(); i++) {
                String prompt = (String) Json.get(post(base, "/apply-template", Map.of("messages", List.of(
                        Map.of("role", "system", "content", system), Map.of("role", "user", "content", inputs.get(i))),
                        "chat_template_kwargs", Map.of("enable_thinking", false))), "prompt");
                List<Long> before = tokens(base, prompt, true);
                for (int l = 0; l < labels.size(); l++) {
                    List<Long> label = tokens(base, labels.get(l), false);
                    double ref = 0;
                    List<Long> at = new ArrayList<>(before);
                    for (long t : label) {
                        ref += next(base, at, t);
                        at.add(t);
                    }
                    ref += next(base, at, end);
                    double ours = ((Number) Json.get(decisions.get(i), "labels", l, "logprob")).doubleValue();
                    assertFalse(Double.isNaN(ref), "a token of " + labels.get(l) + " outside llama-server's top 1000");
                    System.out.printf("[ref] %-38s %-16s fornax %.6f llama-server %.6f%n", inputs.get(i), labels.get(l), ours, ref);
                    worst = Math.max(worst, Math.abs(ours - ref));
                }
            }
            System.out.printf("[ref] worst difference %.2e nats%n", worst);
            if ("cpu".equals(System.getProperty("fornax.backend", System.getenv("FORNAX_BACKEND"))))
                assertTrue(worst <= CPU_TOLERANCE, "worst " + worst);
        }
    }
}
