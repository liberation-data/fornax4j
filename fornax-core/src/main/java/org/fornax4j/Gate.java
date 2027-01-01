package org.fornax4j;

/**
 * Decides, for whoever embeds a {@link LocalRuntime}, whether a model may be used for what is asked of it: set on the
 * runtime with {@link LocalRuntime#gate(Gate)}, once, before its first call and for its life, and none by default, when
 * the runtime decides nothing and works as it always has. So that a host's rules about models (which may run, be loaded, pinned or downloaded) hold however a model
 * was named, a decision is made on the model {@link Resolved resolved}, after the name is resolved and before anything
 * is downloaded or leased, on the very value whose files are then used; and a lease of a model no decision let through
 * is refused. Names whose files are the same share one loaded model, which each lists, unloads and unpins alike once
 * it has been found by it.
 *
 * <p>It covers callers that go through the runtime's own API: its providers' calls (sync, async and deferred), its
 * loads, pins, unloads and unpins, its downloads and their cancels, its estimates and its listings' sizes, voices,
 * contexts and facts. Code in the same JVM that uses fornax-core's internals directly ({@link LocalRuntime#pool()},
 * {@link LocalRuntime#models()}, {@link LocalRuntime#downloads()}, {@link LocalRuntime#in}) is trusted, as is anyone
 * who can write the model cache or the model files as the same OS user: the gate decides on what the runtime is asked,
 * not on what such code does.
 */
@FunctionalInterface
public interface Gate {

    /** What is asked of a model. */
    enum Kind {
        /**
         * A call runs on it, with the capability {@link Resolved#use()} names: found (downloaded first if need be) and
         * leased. For files an engine runs beside a model ({@link LocalRuntime#companionForCall(Resolved)}), whose
         * value has no use, the call they run beside.
         */
        RUN,
        /** It is loaded and left in the pool ({@link LocalRuntime#load}, {@link LocalRuntime#warm}). */
        LOAD,
        /** It is pinned, by a host's request or by a call that pins a model its host keeps pinned. */
        PIN,
        /** It is unpinned. */
        UNPIN,
        /** It is unloaded, with its variants. */
        UNLOAD,
        /**
         * It is downloaded into the cache, without loading it ({@link LocalRuntime#download}): at the commit and files
         * decided on, however its revision moves since.
         */
        DOWNLOAD,
        /** Its download under way is cancelled ({@link LocalRuntime#cancel}). */
        CANCEL,
        /** What loading it would take is worked out ({@link LocalRuntime#estimate}). */
        ESTIMATE,
        /**
         * What its files say of it is read for a listing or an open, without loading it: its sizes, voices, contexts
         * and facts ({@link LocalRuntime#sizes}, {@link LocalRuntime#voices}, {@link LocalRuntime#contexts},
         * {@link LocalRuntime#facts}), and a chat model's template, for its traits or a call's tools: from the files
         * decided on, each checked as at a lease first. Naming a model reads only what resolving it needs, before any
         * decision: what it is for, from the header of the GGUF it names when that is on disk (a path, or a reference
         * in the cache; {@link LocalModels#use(String)}), read once per name, and again once a download fetches it.
         */
        INFO
    }

    /**
     * Lets {@code kind} be done with {@code model} by returning, or refuses it by throwing: a
     * {@link GateRefusedException}, or any other exception, which the runtime throws as one with it as its cause (a 403,
     * or the status and code of a {@link org.fornax4j.api.RefusedException}: a 503 where it couldn't decide). Called
     * on the thread that asked, so a host can read who asked from that thread; for work the runtime runs on a thread
     * of its own (an async call, a live transcription's reads, a download's listing once done), with the asking
     * thread's {@link org.fornax4j.internal.CallScope} key bound there. It may ask the model's files for their
     * SHA-256 ({@link Resolved.File#sha256()}). A file the Hub keeps in git that isn't downloaded yet has none
     * ({@link Resolved.File#contentId()} empty): it is decided on by its repo, commit and path, and decided on again,
     * with its SHA-256, once downloaded and before it is opened. Each file that loads (a split GGUF's later files, and a
     * file put in place of a model's own, decided on as a file run beside it, among them) is pinned to its contents
     * once found, and checked again at each lease, and files run beside a model as they are given to its engine: one
     * changed since is refused.
     */
    void check(Resolved model, Kind kind);
}
