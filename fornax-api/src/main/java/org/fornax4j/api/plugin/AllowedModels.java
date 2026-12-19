package org.fornax4j.api.plugin;

import java.util.Set;

/**
 * Where a server's allowed-models list comes from, in place of its allowed-models file: an organisation's own
 * catalogue of the models it approves. Supplied by a plugin ({@link ServerPlugin#allowedModels}) that the server's
 * settings name for it.
 *
 * <p>With a list, the server runs only the models on it, whatever else its access rules say: an action
 * ({@link Action}) is allowed when its model's id, or its file's SHA-256, is on the list. Asked at each decision, so a
 * list that changes is seen at once: keep it cheap to ask (held in memory, refreshed on its own). A list that throws,
 * returns null, or doesn't answer within the server's time limit refuses the request (503). Called on many threads at
 * once.
 */
@FunctionalInterface
public interface AllowedModels {

    /**
     * The models allowed now: catalogue ids ({@code qwen3-4b}), references ({@code org/name:TAG}) and paths as the
     * server lists them, and SHA-256s of model files in 64 lower-case hex digits. Empty allows none.
     */
    Set<String> allowedModels() throws Exception;
}
