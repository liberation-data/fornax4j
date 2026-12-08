package org.liberationdata.fornax.studio;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Getting models, wherever they go: the one seam behind Get models' routes ({@code /api/catalogue},
 * {@code /api/models/plan}, {@code /api/models/pull} and its cancel), whose two sides are this computer's Hugging Face
 * cache ({@link Pulls}, through {@code FornaxHub}) and a Fornax4j Server's disk ({@link ServerDownloads}, through its
 * download route). The server picks the side by where models run ({@link Placement#onServer}), so a route never
 * decides it, and the page sees the same events from either: {@code start}, {@code progress}, then {@code done},
 * {@code cancelled} or {@code error} (with a {@code reason}, and a {@code message} that names the server for one of
 * its refusals).
 *
 * <p>A model is named as {@code fornax pull} names it: a catalogue id or alias ({@code qwen3-4b}, the studio's
 * {@code image:flux2-klein}), or a Hugging Face reference ({@code org/name[@revision][:TAG]}) where the side takes one.
 */
interface ModelDownloads {

    /**
     * The id a download of {@code name} goes by, checked before a stream begins.
     *
     * @throws IllegalArgumentException for a name this side doesn't take (a 400)
     */
    String id(String name);

    /**
     * The catalogue's sets as Get models lists them: what of each is here (or on the server), what it can do
     * ({@code capabilities}, {@link Catalog#declared}), and what is downloading.
     */
    List<Object> catalogue();

    /** What getting {@code name} would download, and the room for it where it goes; nothing is downloaded. */
    Map<String, Object> plan(String name, String token) throws IOException;

    /**
     * Downloads {@code name}, or watches its download under way, sending its events to {@code sse} until it ends; a page
     * that leaves stops watching, not downloading. {@code token} is the Hub's, for this computer's side alone.
     */
    void pull(String name, String token, Sse sse);

    /**
     * The downloads under way that aren't a catalogue set's (Hugging Face references), by id: the page watches them
     * again when it opens, as it does a set listed as downloading.
     */
    List<String> following();

    /** Stops {@code name}'s download, if one is under way; whether one was. */
    boolean cancel(String name);

    /** As the backend stops: what it follows stops, and this computer's downloads stop where they are, to resume. */
    void cancelAll();
}
