package org.fornax4j.server;

import org.fornax4j.Gate;
import org.fornax4j.Resolved;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.internal.CallScope;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Which models the server runs: with an allowed-models file ({@link FornaxServer.Builder#allowedModels}), read once at
 * start, only those it lists, each decided on through the runtime's {@link Gate}, which the server then sets to
 * {@link #check}: as the runtime resolves a model, before anything is downloaded, loaded or read. Without one, no gate
 * is set and the server works as it did.
 *
 * <p>With the file, each request runs as a {@link Call} of its caller's, bound on the threads its work runs on
 * ({@link CallScope}): what keeps a video job to the caller whose request made it ({@link VideoJobs#sees}).
 */
final class Access {
    /** The caller of a request to a server with no keys. */
    static final String OPEN = "(open)";

    /** No allowed-models file: the server as it was. */
    static final Access NONE = new Access(null);

    /** The models the allowed-models file lists; null without one. */
    private final Set<String> allowed;

    private Access(Set<String> allowed) { this.allowed = allowed; }

    /**
     * The allowed-models {@code file}, read; {@link #NONE} for none.
     *
     * @throws IllegalArgumentException naming the file, for one that can't be read, isn't safe or is malformed
     */
    static Access of(Path file, Consumer<String> log) {
        return file == null ? NONE : new Access(allowedModels(file, p -> ApiKeys.read(p), ApiKeys.processUid(), log));
    }

    /**
     * The allowed-models file's models: one to a line, each a model's id as {@code GET /v1/models} lists it, or the
     * SHA-256 of its main file as {@code sha256sum} prints it (kept in lower case); blank lines and those starting
     * {@code #} skipped. It says what runs, so it is held to the keys file's rule ({@link OwnedFile#unsafe}).
     *
     * @throws IllegalArgumentException naming the file, for one that can't be read, isn't regular, is over 1 MiB,
     *                                  isn't safe, or has a line with a control character in it
     */
    static Set<String> allowedModels(Path file, KeysFile.Reader reader, int uid, Consumer<String> log) {
        String name = "the allowed-models file " + file;
        String irregular = KeysFile.notRegular(file);
        if (irregular != null) throw new IllegalArgumentException(name + " " + irregular.replace("a keys file", "an allowed-models file"));
        byte[] bytes;
        try { bytes = reader.read(file); }
        catch (IOException e) { throw new IllegalArgumentException(name + " " + OwnedFile.reason(e)); }
        catch (IllegalArgumentException e) {   // over the read's 1 MiB
            throw new IllegalArgumentException(name + " is malformed: "
                    + e.getMessage().replace("a keys file", "an allowed-models file"));
        }
        String unsafe = OwnedFile.unsafe(file, uid, OwnedFile.ALLOWED_MODELS);
        if (unsafe != null) throw new IllegalArgumentException(name + " " + unsafe);
        Set<String> out = new LinkedHashSet<>();
        String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\r?\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException(name + " is malformed: line " + (i + 1) + " has a control character in it");
            out.add(sha256(line) ? line.toLowerCase(Locale.ROOT) : line);
        }
        log.accept("allowed models: " + out.size() + (out.isEmpty() ? " (none: every model is refused)" : ""));
        return Set.copyOf(out);
    }

    private static boolean sha256(String s) {
        return s.length() == 64 && s.chars().allMatch(c -> c < 0x80 && Character.digit(c, 16) >= 0);
    }

    /** Whether the server sets its runtime's gate to {@link #check}, and binds each request's call: else it is as it was. */
    boolean gates() { return allowed != null; }

    // ---- calls ----

    /**
     * One request to the server, bound on the threads its work runs on ({@link CallScope}): its caller, by the name of
     * the API key it carried ({@link #OPEN} on a server with no keys), and its id.
     */
    record Call(String caller, String id) {
        /** What binds it, with its caller's key ({@link CallScope#of}), on the thread its work runs on. */
        CallScope.Bound bound() { return new CallScope.Bound(CallScope.of("caller", caller), this); }
    }

    /** A call for {@code caller}, with a new id. */
    static Call call(String caller) { return new Call(caller, UUID.randomUUID().toString()); }

    /** The call bound on this thread; null for none. */
    static Call current() { return CallScope.context() instanceof Call c ? c : null; }

    // ---- decision ----

    /**
     * The catalogue sets the list has let through, by id: what decides on the optional groups run beside them
     * ({@link #besideADecidedModel}). Only listed sets go in, so it holds at most the catalogue's.
     */
    private final Set<String> decidedSets = ConcurrentHashMap.newKeySet();

    /**
     * The runtime's gate: lets {@code model} through when the allowed-models file lists its id, the name it was asked
     * by, or the SHA-256 of its main file, or when it is files the runtime runs beside a model the list let through
     * ({@link #besideADecidedModel}). Which models run doesn't depend on who asks, so work with no request behind it
     * (the server's own at start, a plugin's) is decided on alike.
     *
     * @throws ApiError a 403 for a model the file doesn't list
     */
    void check(Resolved model, Gate.Kind kind) {
        if (listed(model)) {
            if (model.use().isPresent() && ModelCatalog.byName(model.id()).isPresent()) decidedSets.add(model.id());
            return;
        }
        if (model.use().isEmpty() && besideADecidedModel(model)) return;
        throw new ApiError(403, "permission_error", "this model isn't one this server runs for its callers", null,
                "forbidden");
    }

    /** Whether the file lists {@code model}: by its id, the name it was asked by, or the SHA-256 of its main file. */
    private boolean listed(Resolved model) {
        if (allowed.contains(model.id()) || allowed.contains(model.name())) return true;
        String sha = allowed.stream().anyMatch(Access::sha256) ? mainSha256(model) : null;
        return sha != null && allowed.contains(sha);
    }

    /**
     * Whether {@code model}, resolved with no use, is files the runtime itself runs beside a model, picked by the
     * catalogue rather than named by a caller, so the file needn't list them: a catalogue set's optional group
     * ({@code <set>+<group>}: an image set's prompt upsampler), once the list has let its set through; or a set of a
     * kind that is only ever such files (a live transcription's VAD). A catalogue set with a use of its own, asked for
     * as such files, is decided on as the model it is; and a file a request names in place of a model's own (an
     * image's {@code text_encoder}) is decided on by its real path, so the file must list it, by real path or SHA-256.
     */
    private boolean besideADecidedModel(Resolved model) {
        String name = model.name();
        int plus = name.lastIndexOf('+');
        if (plus >= 0) {
            String set = name.substring(0, plus), group = name.substring(plus + 1);
            return decidedSets.contains(set)
                    && ModelCatalog.byName(set).flatMap(s -> s.optionalGroup(group)).isPresent();
        }
        return ModelCatalog.byName(name).filter(s -> s.kind() == ModelSet.Kind.VAD).isPresent();
    }

    /** The SHA-256 of the model's main file where it is on disk and known; else null. */
    private static String mainSha256(Resolved model) {
        try { return model.files().getFirst().sha256().orElse(null); }
        catch (RuntimeException e) { return null; }
    }
}
