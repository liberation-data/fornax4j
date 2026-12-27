package org.fornax4j.hub;

import org.fornax4j.HfCache;
import org.fornax4j.api.Secret;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * The Hugging Face access token, found where {@code huggingface_hub} looks, so a machine set up for {@code hf} needs no
 * more setup for Fornax. Only gated and private repos need one; Fornax sends it to the Hub's host only.
 */
public final class HubToken {
    private HubToken() {}

    /**
     * {@code HF_TOKEN}, else {@code HUGGING_FACE_HUB_TOKEN} (its older name, still read by {@code huggingface_hub}),
     * else the file {@code hf auth login} writes: {@code HF_TOKEN_PATH}, else {@code token} in
     * {@link HfCache#home()} ({@code $HF_HOME}, {@code $XDG_CACHE_HOME/huggingface} or {@code ~/.cache/huggingface}).
     */
    public static Optional<String> find() { return found().map(f -> f.token().reveal()); }

    /** A token and where it came from, in words for a message: a variable's name or a file's path. */
    record Found(Secret token, String from) {
        Found {
            java.util.Objects.requireNonNull(token, "token");
        }

        Found(String token, String from) { this(Secret.of(token), from); }
    }

    /** {@code token} (null or blank: none) from {@code from}, never changing: as a {@link FornaxHub} reads its token. */
    static java.util.function.Supplier<Found> fixed(String token, String from) {
        Found f = token == null || token.isBlank() ? null : new Found(token.trim(), from == null || from.isBlank() ? null : from.trim());
        return () -> f;
    }

    /**
     * The token in {@code file} alone (none when it is missing, empty or unreadable), read once: as the shared server
     * reads its own, from its model cache's {@code token} file, never {@code HF_TOKEN} or the caller's
     * {@code HF_HOME} (#1261).
     */
    static java.util.function.Supplier<Found> file(Path file) {
        return new FileToken(file, fromFile(file).map(t -> new Found(t, "'" + file + "'")).orElse(null));
    }

    /** The token of one file alone ({@link #file}), and that file, so a refusal can say where a token goes. */
    record FileToken(Path file, Found found) implements java.util.function.Supplier<Found> {
        @Override public Found get() { return found; }
    }

    /**
     * What to do to send a token, as a refusal with none says it: for a hub that reads one file alone (the shared
     * server's, and {@code fornax}'s commands', #1261), put it in that file; else set {@code HF_TOKEN}, or log in.
     */
    static String advice(java.util.function.Supplier<Found> token) {
        if (token instanceof FileToken f)
            return "put a token in " + f.file() + " (or run HF_HOME=" + f.file().getParent() + " hf auth login)";
        return "set HF_TOKEN (or run `hf auth login`)";
    }

    /** {@link #find()}, with where it was. */
    static Optional<Found> found() {
        for (String name : new String[] {"HF_TOKEN", "HUGGING_FACE_HUB_TOKEN"}) {
            String env = System.getenv(name);
            if (env != null && !env.isBlank()) return Optional.of(new Found(env.trim(), name));
        }
        Path file = tokenFile();
        return fromFile(file).map(t -> new Found(t, "'" + file + "'"));   // quoted, so fornax-server can cut the path from the prose after it
    }

    /** Where {@code hf auth login} keeps the token. */
    public static Path tokenFile() {
        String path = System.getenv("HF_TOKEN_PATH");
        return path != null && !path.isBlank() ? HfCache.expandHome(path) : HfCache.home().resolve("token");
    }

    static Optional<String> fromFile(Path p) {
        try {
            if (Files.isRegularFile(p)) {
                String t = Files.readString(p).trim();
                if (!t.isEmpty()) return Optional.of(t);
            }
        } catch (IOException ignored) {   // unreadable: as if there were none
        }
        return Optional.empty();
    }
}
