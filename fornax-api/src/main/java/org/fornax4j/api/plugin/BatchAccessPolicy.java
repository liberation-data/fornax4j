package org.fornax4j.api.plugin;

import java.util.List;
import java.util.Map;

/**
 * An {@link AccessPolicy} that decides many actions of one request in one call: where the server has many to decide
 * at once (a model listing's {@code info} on each model it lists, {@code GET /v1/models/{id}} included, and the answer
 * to a download or its cancel, which lists its model as the listing does), it asks {@link #decideAll} for them
 * together, under one of the 64 places and one time limit, rather than {@link #decide} on each. For a plugin that
 * does better with them at once, one that records each decision durably before it answers, for example, which can
 * then do so in one write rather than one per action. Every other action is asked of {@link #decide}, as for any
 * policy. A policy that implements only {@link AccessPolicy} (a lambda, for one) is asked {@link #decide} on each
 * action, each a call of its own with its own time limit.
 */
public interface BatchAccessPolicy extends AccessPolicy {

    /**
     * Whether {@code caller} may do each of {@code actions} now, each decision keyed by the action it is for, so that
     * the answer may be built in any order (from a set, by grouping, sorted). An implementation promises:
     * <ul>
     *   <li>exactly one entry for each action given, keyed by that action, and none for any other;</li>
     *   <li>no null map, and no null key or value in it;</li>
     *   <li>each decision means what a lone {@link #decide} of its action would answer;</li>
     *   <li>the whole answer within the one time limit the server gives the call ({@link #TIME_LIMIT}, 5 seconds), the
     *   same as a lone {@link #decide} gets, not one per action.</li>
     * </ul>
     * The server copies the map within that limit, on the call's own thread. Where it sees a promise broken (an action
     * given with no entry, an entry for one not given, null, a null key or value, or a value that isn't a
     * {@link Decision}, or late), or the call throws, it fails every action in the call closed, never taking part of
     * the answer: a 503 with a generic message, each action recorded as asked where the call was made, since all were
     * then handed to it, and not asked where it never was (given up on before its thread began it, or refused a place
     * as 64 calls are still running). What each decision means it can't check: that promise is the policy's to keep.
     * A listing's model may still be asked of {@link #decide} alone, as the fallback: one the server found only after
     * this call, one that changed since, or one the server's allowed-models file lets through only once another has
     * been (a catalogue set's optional group, after its set).
     *
     * @param actions what is asked, for one request: never empty, no action twice, and read-only
     */
    Map<Action, Decision> decideAll(Caller caller, List<Action> actions) throws Exception;
}
