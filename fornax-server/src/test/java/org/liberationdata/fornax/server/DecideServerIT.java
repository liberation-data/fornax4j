package org.liberationdata.fornax.server;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.api.DecideRequest;
import org.liberationdata.fornax.api.Decider;
import org.liberationdata.fornax.api.Decision;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.LabelScore;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Decide end to end (#769): fornax-api in-process, and through a Fornax4j Server's {@code POST /v1/decide} with
 * fornax-api's client, on Qwen3 0.6B when it is in the Hugging Face cache; skipped otherwise. The two run the same
 * engine on the same prompt in the same pieces, so they give the same logprobs.
 */
class DecideServerIT {
    static final String REPO = "Qwen/Qwen3-0.6B-GGUF", FILE = "Qwen3-0.6B-Q8_0.gguf";
    static final String ISSUE = "Classify the user's issue as a bug report or a feature request.";
    static final List<String> LABELS = List.of("bug", "feature");
    static final List<String> INPUTS = List.of("The app crashes when I click save.", "Please add a dark mode.",
            "Saving a file deletes it instead.");
    static String model;
    static FornaxServer server;
    static Fornax local, remote;

    @BeforeAll
    static void start() throws Exception {
        var p = HfCache.find(REPO, FILE);
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(REPO, FILE));
        model = p.get().toString();
        server = FornaxServer.builder().port(0).model(model).budgetBytes(4L << 30).log(s -> {}).build().start();
        local = Fornax.open(FornaxConfig.local());
        remote = Fornax.open(FornaxConfig.builder().server(URI.create("http://127.0.0.1:" + server.port())).build());
    }

    @AfterAll
    static void stop() {
        if (remote != null) remote.close();
        if (local != null) local.close();
        if (server != null) server.close();
    }

    static List<DecideRequest> requests() {
        return INPUTS.stream().map(i -> DecideRequest.of(ISSUE, i, LABELS)).toList();
    }

    @Test
    void decidesInProcessAndOnAServerAlike() {
        List<Decision> here = local.decider(model).decide(requests());
        List<Decision> there = remote.decider(model).decide(requests());
        assertEquals(List.of("bug", "feature", "bug"), here.stream().map(d -> d.best().label()).toList(), here.toString());
        for (int i = 0; i < here.size(); i++) {
            Decision h = here.get(i), t = there.get(i);
            assertEquals(h.promptTokens(), t.promptTokens());
            double sum = 0;
            for (int j = 0; j < LABELS.size(); j++) {
                LabelScore a = h.labels().get(j), b = t.labels().get(j);
                assertEquals(LABELS.get(j), a.label());
                assertEquals(a.label(), b.label());
                assertEquals(a.logprob(), b.logprob(), 1e-5, "request " + i + " " + a.label());
                assertEquals(a.probability(), b.probability(), 1e-5);
                assertTrue(a.logprob() <= 0);
                sum += a.probability();
            }
            assertEquals(1, sum, 1e-9);
            assertTrue(h.coverage() > 0 && h.coverage() <= 1 + 1e-9, h.toString());
        }
        // one at a time, as in the batch: the instruction kept between requests changes nothing
        Decider d = local.decider(model);
        for (int i = 0; i < INPUTS.size(); i++)
            assertEquals(here.get(i).labels().getFirst().logprob(), d.decide(requests().get(i)).labels().getFirst().logprob(), 1e-5);
    }
}
