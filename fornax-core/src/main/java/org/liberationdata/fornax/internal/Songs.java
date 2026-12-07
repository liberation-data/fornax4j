package org.liberationdata.fornax.internal;

import org.liberationdata.fornax.Audio;

import java.util.Set;

/**
 * Songs made by a song engine's in-process provider (fornax-acestep's, fornax-yue2's), for Fornax4j Server's
 * {@code /v1/audio/songs}, on that provider's pool and {@code close()}: the server reaches every engine through a
 * provider, so that its models load, unload and are pinned as every route's are. fornax-api has no interface for songs
 * yet, so the server calls this one.
 *
 * <p>Here, in fornax-core, as two engine modules implement it and the server calls both: neither depends on the other.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the server and the engine
 * modules are other modules. Don't build on it: it may change or go in any release. Applications make songs with
 * {@code AceStepModel} or {@code Yue2Model}.
 */
public interface Songs {

    /**
     * The longest song a request asks for, in seconds: 10 minutes, acestep.cpp's own limit. Fornax4j Server refuses a
     * longer {@code duration}, and the song providers size a set's working memory for a song this long.
     */
    int MAX_SECONDS = 600;

    /**
     * The most lyrics a request takes, in characters ({@link String#length}: UTF-16 units): a long song's words several
     * times over. Fornax4j Server refuses longer {@code lyrics}, and the ACE-Step provider sizes its lyric encoder's
     * working memory for lyrics this long.
     */
    int MAX_LYRICS = 8192;

    /**
     * The longest {@code prompt} a request takes, in characters ({@link String#length}: UTF-16 units): a style several
     * paragraphs long. Fornax4j Server refuses a longer one, as the song providers' working memory is sized for every
     * text that feeds an encoder: ACE-Step's text encoder (Qwen3-Embedding: 1024 wide, a 3072-wide feed-forward) takes
     * the caption whole, and its tokenizer, byte-level BPE, makes at most 3 tokens of a UTF-16 unit, so at most 6144
     * tokens and the template around them, a few hundred MiB of the encoder's working memory. YuE2 puts the style in its
     * LM's prompt, inside the LM's 24576-token context.
     */
    int MAX_PROMPT = 2048;

    /**
     * What a song is asked for, checked by the server.
     *
     * @param prompt  the song's style: its genre, mood, instruments, voice (ACE-Step's caption, YuE2's style)
     * @param lyrics  the words to sing, or null for the set's own: its lyric LM writes them where it has one, else it
     *                makes an instrumental
     * @param seconds how long the song is
     * @param seed    the seed, for the same song again
     * @param steps   the diffusion steps, or null for the set's own
     */
    record Request(String prompt, String lyrics, int seconds, long seed, Integer steps) {}

    /**
     * The catalogue engines ({@code ModelSet.engine()}) whose sets this makes songs with, the server picking the
     * provider by these; empty for every engine's. An {@code InProcessProvider} has it already, as it was made with.
     */
    Set<String> engines();

    /**
     * The song the model by this name makes for the request, as the engine gives it (48 kHz stereo).
     *
     * @throws IllegalArgumentException as the provider's calls throw: {@code ModelRefusedException} for a model the
     *                                  lookup refuses (another kind, another engine's set), {@code UnknownModelException}
     *                                  for one not here; the engine's for a request it refuses,
     *                                  {@code ContextFullException} for a prompt and lyrics its LM's context can't hold
     * @throws IllegalStateException    "this Fornax is closed", once the provider is closed or it cut the call off
     */
    Audio song(String model, Request request);
}
