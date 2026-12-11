package org.liberationdata.fornax.api;

import java.util.List;

/**
 * A chat model asked to choose among labels ({@link Capability#DECIDE}): each label's probability as the model's
 * answer to an instruction and an input, scored in one pass rather than sampled, so the answer is always one of the
 * labels and says how sure the model was. Every chat model llama.cpp runs decides, in-process or on a Fornax4j Server.
 * Thread-safe.
 *
 * <p>The model reads the instruction and the labels as its system message and the input as the user's, and each label
 * is scored as its whole answer, the end of its turn included, so that labels which share a beginning ("bug", "bug
 * report") stand apart. Thinking is off: a label is the answer itself.
 */
public interface Decider extends Model {

    /**
     * The model's choice among the request's labels.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for a request {@link DecideRequest} says is
     *         refused; and, once the model is loaded, for a label of more than 64 tokens, or a prompt and label longer
     *         than the model's context
     * @throws UnsupportedCapabilityException for images to a model without {@link Capability#VISION}, or for a model
     *         without {@link Capability#DECIDE} (one jitllm runs, or one on a Fornax4j Server from before deciding,
     *         which lists no {@code decide}), before anything is sent or loaded
     * @throws IllegalStateException in-process, for a model loaded with several slots (a runtime's {@code parallel}
     *         above 1), which can't decide yet: run it with one
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server
     * @throws ModelRefusedException from a Fornax4j Server whose language engine doesn't decide (jitllm), or whose model
     *         has several slots ({@code --parallel} above 1)
     * @throws UnsupportedByServerException from a Fornax4j Server whose model lists {@code decide} but which answers
     *         {@code POST /v1/decide} with a 404 that isn't {@code model_not_found}, as one without the route does
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with other than a decision for each request
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    Decision decide(DecideRequest request);

    /**
     * Each request's decision, in order: what {@link #decide(DecideRequest)} gives for each, alike whether it is asked
     * alone or here. Consecutive requests with the same instruction, labels and system go to the engine (or the server)
     * as one call, which reads their shared system message once rather than for each, so many inputs against one
     * instruction cost little more than their own tokens.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for no requests, more than 256, or one
     *         {@link DecideRequest} says is refused; and as {@link #decide(DecideRequest)} throws
     */
    List<Decision> decide(List<DecideRequest> requests);
}
