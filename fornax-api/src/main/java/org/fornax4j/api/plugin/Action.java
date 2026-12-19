package org.fornax4j.api.plugin;

import java.util.Objects;

/**
 * What a caller asks the server to do, as its access rules ({@link AccessPolicy}) are asked about it: the kind of work
 * and the model it would run on, named as the server resolved it. Asked after the name is resolved and before
 * anything is loaded or downloaded, so a refusal costs nothing, and an alias, a reference and a path that name one model
 * can't be told apart to get round a rule.
 *
 * @param kind   the kind of work: one of this type's constants ({@link #CHAT}, {@link #EMBED}, ..., {@link #LOAD},
 *               {@link #UNLOAD}, {@link #PIN}, {@link #UNPIN}, {@link #DOWNLOAD}); a later server may add kinds
 * @param model  the model's id: a catalogue alias as its catalogue id and a reference as given, as the server lists
 *               them ({@code GET /v1/models}); a path on disk as its real path (links followed, {@code .} and
 *               {@code ..} gone), which the listing doesn't give (it lists a path as it was named), so that two
 *               spellings of one file are one id
 * @param sha256 the SHA-256 of the model's file, in lower-case hex, where it is on disk: a model of one file, that
 *               file; a catalogue set of several, the first its catalogue entry lists. Null for a model not (or not
 *               wholly) on disk yet
 */
public record Action(String kind, String model, String sha256) {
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
    }
}
