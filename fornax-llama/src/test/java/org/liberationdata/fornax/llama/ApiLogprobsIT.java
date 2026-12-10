package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.ChatDelta;
import org.liberationdata.fornax.api.ChatRequest;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Message;
import org.liberationdata.fornax.api.Reply;
import org.liberationdata.fornax.api.TokenLogprob;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * fornax-api's logprobs in-process ({@link ChatRequest#withLogprobs}): the engine's tokens on the reply and on the
 * pieces of the answer that finish them, the pieces' joined the reply's, their bytes the text's; the reasoning's left
 * out; none unless asked (#683). Each call checked against itself, never against a second call's reply: on a GPU the
 * logits move with the batch. Against Qwen3 0.6B, when it's in the Hugging Face cache and the native library is built;
 * skipped otherwise.
 */
class ApiLogprobsIT {
    static Fornax fornax;
    static Chat chat;

    @BeforeAll
    static void open() {
        var p = HfCache.find(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE);   // the native library as LogprobsIT finds it
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(BatchedLlamaIT.REPO, BatchedLlamaIT.FILE));
        String gguf = p.get().toString();
        fornax = Fornax.open(FornaxConfig.local());
        chat = fornax.chat(gguf);
    }

    @AfterAll
    static void close() { if (fornax != null) fornax.close(); }

    private static final List<Message> CAPITAL = List.of(Message.user("What is the capital of France? Answer in one sentence."));

    /** A reply and the deltas it streamed. */
    private record Streamed(Reply reply, List<ChatDelta> deltas) {
        List<TokenLogprob> deltasTokens() { return deltas.stream().flatMap(d -> d.logprobs().stream()).toList(); }
    }

    private static Streamed ask(ChatRequest request) {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        Reply r = chat.chat(request, deltas::add);
        return new Streamed(r, List.copyOf(deltas));
    }

    private static byte[] bytes(List<TokenLogprob> tokens) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (TokenLogprob t : tokens) out.writeBytes(t.bytes());
        return out.toByteArray();
    }

    /**
     * The reply's tokens are its text's, byte for byte, and the deltas' joined; only TEXT deltas have any; each a logprob
     * at most 0, with at most {@code top} alternatives (as many as asked: Qwen3 has far more tokens), likeliest first.
     */
    private static void tokensAreTheText(Streamed s, int top) {
        Reply r = s.reply();
        assertFalse(r.text().isEmpty(), r.toString());
        assertFalse(r.logprobs().isEmpty(), r.toString());
        assertArrayEquals(r.text().getBytes(StandardCharsets.UTF_8), bytes(r.logprobs()), "the tokens' bytes are the text's");
        assertEquals(r.logprobs(), s.deltasTokens(), "the deltas' tokens, joined, are the reply's");
        assertTrue(s.deltas().stream().filter(d -> d.kind() != ChatDelta.Kind.TEXT).allMatch(d -> d.logprobs().isEmpty()));
        for (TokenLogprob t : r.logprobs()) {
            assertTrue(t.logprob() <= 0, t.toString());
            assertEquals(top, t.top().size(), t.toString());
            for (int i = 0; i < t.top().size(); i++) {
                TokenLogprob a = t.top().get(i);
                assertTrue(a.logprob() <= 0, t.toString());
                assertEquals(List.of(), a.top(), "an alternative has none of its own");
                if (i > 0) assertTrue(a.logprob() <= t.top().get(i - 1).logprob(), "likeliest first: " + t);
            }
        }
    }

    @Test void theTokensAreTheTextsWithTheirAlternatives() {
        Streamed s = ask(ChatRequest.of(CAPITAL).withThinking(false).withTemperature(0).withMaxTokens(24).withLogprobs(5));
        tokensAreTheText(s, 5);
        assertTrue(s.reply().text().contains("Paris"), s.reply().text());
        // greedy: each token chosen is its place's likeliest
        for (TokenLogprob t : s.reply().logprobs()) assertEquals(t.top().getFirst().logprob(), t.logprob(), 1e-6, t.toString());
    }

    @Test void noAlternativesAreTheTokensAlone() {
        tokensAreTheText(ask(ChatRequest.of(CAPITAL).withThinking(false).withMaxTokens(16).withLogprobs(0)), 0);
    }

    /** The reasoning's tokens aren't listed: the answer's alone, as OpenAI has nowhere for the others. */
    @Test void theReasoningsTokensArentListed() {
        Streamed s = ask(ChatRequest.of(List.of(Message.user("What is 2 + 2? Answer with the number.")))
                .withThinking(true).withMaxTokens(600).withLogprobs(2));
        assertFalse(s.reply().reasoning().isEmpty(), s.reply().toString());
        tokensAreTheText(s, 2);
    }

    @Test void noneUnlessAsked() {
        Streamed s = ask(ChatRequest.of(CAPITAL).withThinking(false).withMaxTokens(16));
        assertFalse(s.reply().text().isEmpty());
        assertEquals(List.of(), s.reply().logprobs());
        assertTrue(s.deltas().stream().allMatch(d -> d.logprobs().isEmpty()));
        // in-process, the reply says where the call's time went: the model's own time, past its wait and load
        assertTrue(s.reply().timing().ran().isPositive(), s.reply().timing().toString());
    }
}
