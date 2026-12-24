package org.fornax4j.internal;

import org.fornax4j.api.SharedLocations;

import java.util.Map;

/**
 * The shared server's locations for the worker processes of this JVM (#1261), when it is the shared server: each
 * worker's environment is then made as the launcher makes the shared server's
 * ({@link SharedLocations#cacheEnvironment}): its model cache as {@code HF_HOME}, its model folders as
 * {@code FORNAX_MODEL_DIRS}, and none of the {@code HF_HUB_CACHE}, {@code HF_ENDPOINT}, {@code HF_HUB_OFFLINE}, token or
 * model-folder variables of the environment {@code fornax server} was started with. So a shared server run in the
 * foreground gives its workers what a detached one, whose own environment the launcher made, gives them.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class SharedWorkers {
    private SharedWorkers() {}

    private static volatile SharedLocations shared;

    /** Makes every worker started from now on in this JVM a shared server's, of {@code locations}; null for none. */
    public static void use(SharedLocations locations) { shared = locations; }

    /**
     * Makes {@code env}, a worker's trimmed environment, the shared server's, when this JVM is the shared server: its
     * cache ({@link SharedLocations#cacheEnvironment}), and the backend and CPU opt-in its config sets
     * ({@link SharedLocations#backend}, {@link SharedLocations#allowCpu}), as this JVM runs on them
     * ({@link #useBackend}). Not its {@code library-path}: a worker loads the libraries this JVM loaded, by the
     * environment it was started with.
     */
    public static void apply(Map<String, String> env) {
        SharedLocations l = shared;
        if (l == null) return;
        l.cacheEnvironment(env);
        if (l.backend() != null) env.put("FORNAX_BACKEND", l.backend());
        if (l.allowCpu() != null) env.put("FORNAX_ALLOW_CPU", l.allowCpu().toString());
    }

    /**
     * Makes this JVM, the shared server run in the foreground, take the backend and CPU opt-in {@code l}'s config sets,
     * over its own environment's: as the system properties Fornax reads before {@code FORNAX_BACKEND} and
     * {@code FORNAX_ALLOW_CPU}. Before any engine loads. Nothing for a key the config doesn't set.
     */
    public static void useBackend(SharedLocations l) {
        if (l.backend() != null) System.setProperty("fornax.backend", l.backend());
        if (l.allowCpu() != null) System.setProperty("fornax.allowCpu", l.allowCpu().toString());
    }

    /** The shared server's locations when this JVM is the shared server, else null: for its errors' advice. */
    public static SharedLocations current() { return shared; }
}
