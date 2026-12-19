package org.fornax4j.api.plugin;

import java.util.Objects;

/**
 * What a caller asks the server to do, as its access rules ({@link AccessPolicy}) are asked about it: the kind of work
 * and the model it would run on, named as the server resolved it. Asked after the name is resolved and before
 * anything is loaded or downloaded, so a refusal costs nothing, and an alias, a reference and a path that name one model
 * can't be told apart to get round a rule. Make one with {@link #of(String, String)} or
 * {@link #of(String, String, String, String)}: a later version may add components, and keeps these factories as they are.
 * The server fills in {@link #request} on the actions it decides; the factories leave it null.
 *
 * @param kind   the kind of work: one of this type's constants ({@link #CHAT}, {@link #EMBED}, ..., {@link #LOAD},
 *               {@link #UNLOAD}, {@link #PIN}, {@link #UNPIN}, {@link #DOWNLOAD}); a later server may add kinds, so a
 *               policy should refuse a kind it doesn't know rather than allow it
 * @param model  the model's id, one for each model however it is named: a catalogue alias as its catalogue id; a
 *               path on disk as its real path (links followed, {@code .} and {@code ..} gone); a Hugging Face
 *               reference ({@code owner/repo[@revision][:tag]}) with its {@code owner/repo} in lower case, no
 *               {@code @main}, and, where the server's cache has the model, the tag the path in the repo of the file it
 *               picks ({@code owner/repo:Model-Q4_K_M.gguf} for {@code Owner/Repo@main:q4_k_m}); a reference not in the
 *               cache yet keeps its tag, a quant in lower case. The listing ({@code GET /v1/models}) gives paths and
 *               references as they were named, so a rule on one should be written in this form
 * @param sha256 the SHA-256 of the model's file, in lower-case hex, where it is on disk: a model of one file, that
 *               file; a catalogue set of several, the first its catalogue entry lists. Null for a model not (or not
 *               wholly) on disk yet. Read when it is decided: the server loads the file later, and a file changed
 *               between the two isn't seen (whoever may write the model files is trusted with what runs)
 * @param via    the plugin whose call it is, by its name: for a call a plugin makes on its own or for a caller it names
 *               ({@link PluginContext#onBehalfOf}); null for a request to the server's routes, and for the server's
 *               own work. So a rule can tell "plugin X, for alice" from alice herself
 * @param request the id the server gave the request or call this action is decided for: what lets a plugin match what
 *                it decided ({@link AccessPolicy#decide}) with the record it is later given ({@link Event#request}).
 *                Made by the server, opaque, and unique among the ids one server run gives; never taken from anything a
 *                client sends. One HTTP request to the server's routes has one id: every action decided in it, and its
 *                one record, carry it, as do the calls a plugin makes inside it ({@code PluginContext.fornax()}, and
 *                an {@link PluginContext#onBehalfOf} run inside it, whose own record carries it too). The server's own
 *                work at start (its saved pins, the models it starts with) has one id for that start, shared by every
 *                action it decides and its one record. Outside a request, each call a plugin makes on its own, and
 *                each call on an embedding app's {@code FornaxServer.fornax()}, has an id of its own; each
 *                {@link PluginContext#onBehalfOf} has one, shared by every call in it and its record, and by an
 *                {@code onBehalfOf} run inside it, whose own record carries it too. Null for an action not made by the
 *                server (the factories')
 */
public record Action(String kind, String model, String sha256, String via, String request) {
    /** A chat completion. */
    public static final String CHAT = "chat";
    /** Embeddings. */
    public static final String EMBED = "embed";
    /** Documents scored against a query. */
    public static final String RERANK = "rerank";
    /** A choice among labels. */
    public static final String DECIDE = "decide";
    /** Images drawn from a prompt. */
    public static final String IMAGES = "images";
    /** Images edited. */
    public static final String EDIT = "edit";
    /** Speech. */
    public static final String SPEAK = "speak";
    /** A transcription. */
    public static final String TRANSCRIBE = "transcribe";
    /** A song split into stems. */
    public static final String STEMS = "stems";
    /** A song. */
    public static final String SONG = "song";
    /** A video clip made ({@code POST /v1/videos}), or a video job stopped and deleted ({@code DELETE /v1/videos/{id}}). */
    public static final String VIDEO = "video";
    /** Objects found in an image. */
    public static final String DETECT = "detect";
    /** A model loaded ({@code POST /v1/models/{id}/load}). */
    public static final String LOAD = "load";
    /** A model unloaded ({@code POST /v1/models/{id}/unload}). */
    public static final String UNLOAD = "unload";
    /** A model pinned ({@code POST /v1/models/{id}/pin}). */
    public static final String PIN = "pin";
    /** A model unpinned ({@code DELETE /v1/models/{id}/pin}). */
    public static final String UNPIN = "unpin";
    /**
     * A model downloaded ({@code POST /v1/models/{id}/download}), or its download stopped and its partial files deleted
     * ({@code DELETE /v1/models/{id}/download}).
     */
    public static final String DOWNLOAD = "download";

    public Action {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(model, "model");
        if (sha256 != null && (sha256.length() != 64 || !sha256.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f')))
            throw new IllegalArgumentException("a model's sha256 is 64 lower-case hex digits");
        if (via != null && (via.isEmpty() || via.chars().anyMatch(Character::isISOControl)))
            throw new IllegalArgumentException("a plugin's name, via, is one line and not empty");
        if (request != null && (request.isEmpty() || request.chars().anyMatch(Character::isISOControl)))
            throw new IllegalArgumentException("a request's id is one line and not empty");
    }

    /** {@code kind} on {@code model}, its file's SHA-256 not known, asked directly (no plugin's call). */
    public static Action of(String kind, String model) { return new Action(kind, model, null, null, null); }

    /** {@code kind} on {@code model}, with its file's SHA-256 (null for not known), by plugin {@code via} (null for none). */
    public static Action of(String kind, String model, String sha256, String via) {
        return new Action(kind, model, sha256, via, null);
    }
}
