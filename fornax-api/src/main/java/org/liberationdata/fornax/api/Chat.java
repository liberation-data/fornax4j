package org.liberationdata.fornax.api;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

/**
 * A model that reads text and answers in text ({@link Capability#CHAT}). Thread-safe.
 *
 * <p>{@link #chat(List)} asks with a conversation alone. {@link #chat(ChatRequest, Consumer)} asks with everything a
 * chat application needs, and streams the reply: its pieces as they are generated, the reasoning's apart from the
 * answer's, then the whole {@link Reply}, with the tools the model called and how long it took.
 *
 * <p>The pieces go to a callback, not to a {@link java.util.concurrent.Flow.Publisher} of them: a reply ends in a
 * result (the finish reason, the tool calls, the tokens) that a stream of text pieces has no place for, a model can't be
 * slowed by back pressure (it generates at its own pace, and a reply is held in memory either way), and a callback is a
 * lambda where a subscriber is four methods. Cancelling the future, or throwing from the callback, stops the reply.
 */
public interface Chat extends Model {

    /**
     * The model's answer to the conversation so far: its text, finish reason and token counts.
     *
     * @throws IllegalArgumentException for no messages, before anything is sent or loaded; and for a conversation longer
     *         than the model's context, the request's fault in-process as on a server; and for images refused as
     *         {@link #chat(ChatRequest, Consumer)} refuses them
     * @throws ContextFullException for a conversation longer than the context the model was loaded with: an
     *         {@link IllegalArgumentException}, which a caller can tell from the request's other faults and answer with a
     *         shorter conversation or a larger context ({@link Fornax#load(String, int)})
     * @throws UnsupportedCapabilityException before anything is sent or loaded, for images to a model without
     *         {@link Capability#VISION}
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with something that isn't a chat completion
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    Reply chat(List<Message> messages);

    /**
     * {@link #chat}, off the calling thread. Cancelling the future stops the answer. The future fails as {@link #chat}
     * does, with the exception itself ({@link ModelFailedException} for a model that failed) rather than a wrapper.
     */
    CompletableFuture<Reply> chatAsync(List<Message> messages);

    /**
     * The model's answer to {@code request}, its pieces given to {@code onDelta} as they are generated (after the
     * model's load, {@link ChatDelta.Kind#LOADING} and {@link ChatDelta.Kind#LOADED}, when the call loads it), and the
     * whole reply returned: its text (the answer's pieces, joined), reasoning (the reasoning's pieces, joined), tool
     * calls, finish reason, token counts and times. What it does is {@link #chatAsync(ChatRequest, Consumer)}'s, waited
     * for: the pieces arrive on another thread. Interrupting the calling thread stops the reply and throws a
     * {@link CancellationException}, keeping the interrupt.
     *
     * @param onDelta takes each piece, in order and one at a time; quickly, as the model waits for it. An exception it
     *                throws stops the reply, and this throws it
     * @throws IllegalArgumentException before anything is sent or loaded, for no messages, a temperature outside 0 to
     *         2, a top-p or min-p outside 0 to 1, fewer than 1 max token, a response schema that isn't a JSON object, an
     *         image that isn't a PNG, or images of more than 67 megapixels in all; and, in-process as from a server, for a tool's parameters or a
     *         response schema the engine's grammar can't take, or a conversation longer than the model's context; and for
     *         tools to a model whose chat template can't be read, which would drop them, or tools with a response schema
     *         to one that calls them through the generic format ({@link Capability#GENERIC_TOOLS}); and, once it has
     *         replied, for a reply there cut off by max tokens before its tool call or answer is complete
     * @throws ContextFullException for a conversation longer than the context the model was loaded with: an
     *         {@link IllegalArgumentException}, which a caller can tell from the request's other faults and answer with a
     *         shorter conversation or a larger context ({@link Fornax#load(String, int)})
     * @throws UnsupportedCapabilityException before anything is sent or loaded, for images to a model without
     *         {@link Capability#VISION}
     * @throws ModelFailedException as {@link #chat(List)} does
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with something that isn't a chat completion
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     * @throws IllegalStateException once the {@link Fornax} is closed
     */
    default Reply chat(ChatRequest request, Consumer<ChatDelta> onDelta) {
        CompletableFuture<Reply> reply = chatAsync(request, onDelta);
        try {
            return reply.get();
        } catch (InterruptedException e) {
            reply.cancel(true);
            Thread.currentThread().interrupt();
            throw new CancellationException("interrupted while waiting for the reply");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            if (e.getCause() instanceof Error err) throw err;
            throw new IllegalStateException(e.getCause());
        }
    }

    /**
     * {@link #chat(ChatRequest, Consumer)}, off the calling thread. Cancelling the future stops the reply: in-process
     * the engine stops after the token under way, and on a Fornax4j Server the request is hung up, which stops the
     * generation there; no new piece is given to {@code onDelta} after it, though one already being given may still
     * arrive. The future fails as
     * {@link #chat(ChatRequest, Consumer)} throws, with the exception itself rather than a wrapper; a request refused
     * before anything is sent or loaded is thrown here instead, as {@link #chatAsync(List)} throws it.
     */
    CompletableFuture<Reply> chatAsync(ChatRequest request, Consumer<ChatDelta> onDelta);
}
