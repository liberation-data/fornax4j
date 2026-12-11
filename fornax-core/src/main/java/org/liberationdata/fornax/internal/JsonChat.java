package org.liberationdata.fornax.internal;

import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.Scored;
import org.liberationdata.fornax.api.internal.Decisions;
import org.liberationdata.fornax.api.internal.Json;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.DecideRequest;
import org.liberationdata.fornax.api.Decision;
import org.liberationdata.fornax.api.Embeddings;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Chat, decisions, embeddings and reranking as Fornax4j Server's routes run them, on a language engine's in-process
 * provider (fornax-llama's, or fornax-jitllm's): the request as OpenAI-style JSON and the engine's whole reply as
 * JSON, with its tool calls and reasoning. The server runs these on the same provider, pool and {@code close()} a {@code Fornax.open()} caller gets,
 * so each capability has one implementation.
 *
 * <p>On the provider, not on a model's handle, as {@code Transcripts} is on whisper's: the server finds a model for the
 * route's use whatever its name says (a GGUF named on {@code /v1/embeddings} is loaded for embeddings, even if its name
 * and header would say chat), where {@code open} would go by the name.
 *
 * <p>The calls fail as {@link org.liberationdata.fornax.InProcessProvider}'s do, with one difference that is the point:
 * the engine's own failures come through untranslated, with their code ({@code "llama chat failed (rc=2): ..."}), so
 * that the server can tell a prompt longer than the context ({@code context_length_exceeded}) from a schema it can't
 * take.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the server is another module.
 * Don't build on it: it may change or go in any release. Applications chat through
 * {@link org.liberationdata.fornax.api.Chat} and embed through {@link org.liberationdata.fornax.api.Embedder}.
 */
public interface JsonChat {

    /**
     * What starts a piece of reasoning that {@link #chatJson} gives {@code onContent} for a request with
     * {@code "stream_reasoning": true}: a control character (the native engine's {@code REASONING_MARK}).
     * Content that happens to begin with it gets {@link #CONTENT_MARK} in front. Without it, the reasoning comes only
     * in the whole reply, as {@code reasoning_content}; an engine that doesn't stream reasoning ignores it.
     */
    char REASONING_MARK = '\u0001';

    /**
     * What starts a piece of a tool call that {@link #chatJson} gives {@code onContent} for a request with
     * {@code "stream_tool_calls": true}, as the native engine's {@code TOOL_CALL_MARK}: then {@code {"index", "name",
     * "arguments"}} for a call's first piece, once its name is whole, and {@code {"index", "arguments"}} for more of its
     * arguments, one call's pieces all before the next call's (#392). The whole reply still has every call whole; an
     * engine that doesn't stream them ignores it.
     */
    char TOOL_CALL_MARK = '\u0002';

    /**
     * What starts the logprobs that {@link #chatJson} gives {@code onContent} for a request with {@code "logprobs":
     * true}, as the native engine's {@code LOGPROBS_MARK}: then a JSON array of tokens, as OpenAI's
     * {@code logprobs.content} lists them, those the piece of content just after it brings (#667). The whole reply has
     * them all, as {@code "logprobs"}; an engine that can't give them refuses the request (jitllm).
     */
    char LOGPROBS_MARK = '\u0003';

    /**
     * What starts a piece of content that would otherwise read as marked, where pieces are marked (a request with
     * {@code "stream_reasoning"}, {@code "stream_tool_calls"} or {@code "logprobs"} true): content that itself begins
     * with one of the marks' characters, this one's included, which a model can generate (#687). Other pieces of content
     * go unmarked, so a stream that asks for no marks is the content alone, as it always was.
     */
    char CONTENT_MARK = '\u0004';

    /** Whether a request ({@code chatJson}'s, parsed) asks for marked pieces: then content is marked as needed. */
    static boolean marked(Object request) {
        for (String flag : new String[] {"stream_reasoning", "stream_tool_calls", "logprobs"})
            if (Boolean.TRUE.equals(org.liberationdata.fornax.Json.get(request, flag))) return true;
        return false;
    }

    /** A piece of content as an engine streams it where pieces are marked: after {@link #CONTENT_MARK} if it needs one. */
    static String content(String piece) {
        return piece.isEmpty() || piece.charAt(0) > CONTENT_MARK ? piece : CONTENT_MARK + piece;
    }

    /**
     * A piece's mark, where pieces are marked: {@link #REASONING_MARK}, {@link #TOOL_CALL_MARK} or
     * {@link #LOGPROBS_MARK}, or 0 for content (see {@link #unmarked}).
     */
    static char mark(String piece) {
        char c = piece.isEmpty() ? 0 : piece.charAt(0);
        return c == REASONING_MARK || c == TOOL_CALL_MARK || c == LOGPROBS_MARK ? c : 0;
    }

    /**
     * onContent for an engine whose pieces are all content (jitllm's): where the request asks for marks, each piece
     * goes through {@link #content}, as llama.cpp's engine marks it; otherwise onContent itself (null stays null).
     */
    static Consumer<String> contentOnly(Object request, Consumer<String> onContent) {
        return onContent != null && marked(request) ? piece -> onContent.accept(content(piece)) : onContent;
    }

    /** A piece without its mark, where pieces are marked: content's own text, without a {@link #CONTENT_MARK}. */
    static String unmarked(String piece) {
        return !piece.isEmpty() && piece.charAt(0) <= CONTENT_MARK && piece.charAt(0) >= REASONING_MARK
                ? piece.substring(1) : piece;
    }

    /**
     * Refuses a chat or embedding model this engine can't run before anything is loaded or downloaded, so that a stream
     * can still answer with an error status: a model the engine doesn't run, or, for chat, images to a model that isn't
     * a vision model.
     *
     * @param model  the model found for its use (chat or embeddings, {@code LocalModels.find}), its files fetched or not
     * @param images whether the request has images in it (only a chat's can)
     * @throws org.liberationdata.fornax.ModelRefusedException for the model itself (the engine doesn't run it): the
     *                                                         model's fault
     * @throws IllegalArgumentException                        for the request's messages (images the model can't take)
     */
    void check(Found model, boolean images);

    /**
     * Refuses a chat with tools on a model that can't call them, before anything is loaded: one the engine would answer
     * with the tools dropped without a word (a chat template it can't read). A model whose GGUF isn't downloaded yet
     * passes here, and is checked once it is, before the chat runs. Nothing by default: an engine that runs no tools
     * refuses them itself (jitllm).
     *
     * @param model the model found for chat ({@code LocalModels.find}), its files fetched or not
     * @throws IllegalArgumentException naming the model, for one whose template can't be read (or has no tool-call
     *                                  format, when the engine has no generic format for one)
     */
    default void checkTools(Found model) {}

    /**
     * {@link #checkTools(Found)}, and what the engine can't take of this request's tools, before anything is loaded:
     * a response schema with them, for a model whose tools go through the language engine's generic format.
     * {@link #checkTools(Found)} by default.
     *
     * @param requestJson the request as {@code chatJson} takes it
     * @throws IllegalArgumentException naming the model
     */
    default void checkTools(Found model, String requestJson) { checkTools(model); }

    /**
     * What the chat template in this GGUF can do beyond chat, {@code TOOLS}, {@code GENERIC_TOOLS} and
     * {@code THINKING}, read from its header without loading the model: the traits {@code GET /v1/models} lists, as the
     * in-process providers list them. None by default: an engine that runs no tools says so (jitllm).
     */
    default Set<Capability> templateTraits(Path gguf) { return Set.of(); }

    /**
     * Whether this engine reads chat templates as llama.cpp does ({@link #templateTraits}), so a catalogue chat model
     * lists the traits the catalogue declares for it ({@code LocalModels.declares}). False by default (jitllm).
     */
    default boolean readsTemplates() { return false; }

    /**
     * The engine's reply to an OpenAI-style chat request: {@code {"message": {"role", "content", "reasoning_content",
     * "tool_calls"}, "finish_reason", "usage"}}, the model found for chat whatever its name says. Call {@link #check}
     * first: this doesn't look at the request's images.
     *
     * @param model       the model's name, as {@link #check}'s was found by
     * @param requestJson the request as the engine takes it ({@code chatJson})
     * @param onContent   the content as it is generated, or null; a piece it throws for (a client that has gone) fails
     *                    the call with that exception
     * @param stop        attached to this request while it runs: a stop ends it with the text so far, and stops only it,
     *                    never another request on the same model's other slots
     * @param loads       told when this call loads the model, and when it is ready ({@link LoadListener#NONE} for a
     *                    caller who doesn't stream): what a server's stream says in its load comments
     * @throws IllegalStateException the engine's failure as it is, its code in the message; "this Fornax is closed" if
     *                               the provider closes; and as {@code InProcessProvider.call} throws (a
     *                               {@code ModelRefusedException} for a model the lookup refuses, fornax-api's
     *                               {@code ModelFailedException} for a model that failed)
     */
    String chatJson(String model, String requestJson, Consumer<String> onContent, Stopper stop, LoadListener loads);

    /**
     * One embedding per text, normalised, and the tokens they took, the model found for embeddings whatever its name
     * says. The texts are the caller's to check: none empty, none with a NUL in it.
     *
     * @throws IllegalArgumentException a text the engine refused (one longer than the context), with the engine's message
     *                                  without its code, and the engine's exception, with it, as its cause; and as
     *                                  {@code InProcessProvider.call} throws
     */
    Embeddings embed(String model, List<String> texts);

    /**
     * A reranking's scores, one per document, and the tokens it took.
     *
     * @param scores each document's score, its {@link Scored#index} its place in the documents given, in no particular
     *               order: the caller sorts them as it answers
     * @param tokens the tokens the engine read for them: every query and document pair counted whole, as the model read
     *               it (the query, the document and the reranker's prompt template around them)
     */
    record Ranking(List<Scored> scores, int tokens) {
        public Ranking { scores = List.copyOf(scores); }

        /** As fornax-api's {@link org.liberationdata.fornax.api.Ranking}: best first, as a server's reply orders them. */
        public org.liberationdata.fornax.api.Ranking ranking() {
            return new org.liberationdata.fornax.api.Ranking(scores.stream()
                    .map(s -> new org.liberationdata.fornax.api.Ranking.Score(s.index(), s.score()))
                    .sorted(org.liberationdata.fornax.api.Ranking.BEST_FIRST).toList(), tokens);
        }
    }

    /**
     * How well each document answers the query, the model found for reranking ({@code LocalModels.find}), its GGUF's own
     * rerank prompt making each pair. The query and documents are the caller's to check: the query not empty, none with
     * a NUL in it. An engine that doesn't rerank (jitllm) says so; its provider then lists no {@code RERANK} capability,
     * which the server checks first.
     *
     * @throws IllegalArgumentException a pair the engine refused (one longer than the context), with the engine's
     *                                  message without its code, and the engine's exception as its cause; and as
     *                                  {@code InProcessProvider.call} throws
     */
    default Ranking rerank(String model, String query, List<String> documents) {
        throw new UnsupportedOperationException("this language engine doesn't rerank");
    }

    /**
     * The engine's reply to a decide request ({@code fornax_llama_decide_json}'s, as {@code Decisions.engineRequest}
     * builds it), the model found for chat whatever its name says. Call {@link #checkDecide} first. An engine that
     * doesn't decide (jitllm) says so; its models then list no {@code DECIDE} capability, which the server checks
     * first.
     *
     * @throws IllegalArgumentException a request the engine refused (a label of more than 64 tokens, a prompt and label
     *                                  past the context), with the engine's message; and as
     *                                  {@code InProcessProvider.call} throws
     */
    default String decideJson(String model, String requestJson) {
        throw new UnsupportedOperationException("this language engine doesn't decide");
    }

    /**
     * Refuses a chat model the engine can't decide with as it would load it, before anything is loaded: llama.cpp's
     * with several slots. Nothing by default.
     *
     * @param model the model found for chat ({@code LocalModels.find}), its files fetched or not
     * @throws IllegalStateException naming the model and what to change
     */
    default void checkDecide(Found model) {}

    /**
     * fornax-api's decisions in-process, of requests already checked ({@code Requests.decide}): each run of requests
     * with one instruction, labels and system prompt ({@link Decisions#runs}) one {@link #decideJson} call, as a
     * server's {@code /v1/decide} makes one of its inputs.
     *
     * @throws IllegalArgumentException as {@link #decideJson} throws
     */
    default List<Decision> decisions(String model, List<DecideRequest> requests) {
        List<Decision> out = new ArrayList<>(requests.size());
        for (List<DecideRequest> run : Decisions.runs(requests)) {
            String reply = decideJson(model, Json.write(Decisions.engineRequest(run)));
            out.addAll(Decisions.decisions(Json.parse(reply), run.getFirst().labels(), run.size()));
        }
        return out;
    }

    /**
     * fornax-api's reranking in-process: the query and documents checked as a server checks them
     * ({@link Requests#rerankQuery}, {@link Requests#documents}), then {@link #rerank}'s scores, best first.
     *
     * @throws IllegalArgumentException as those checks and {@link #rerank} throw
     */
    default org.liberationdata.fornax.api.Ranking ranking(String model, String query, List<String> documents) {
        String q = Requests.rerankQuery(query);
        return rerank(model, q, Requests.documents(documents)).ranking();
    }
}
