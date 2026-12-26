package org.fornax4j.cli;

import org.fornax4j.HfCache;
import org.fornax4j.api.SharedLocations;
import org.fornax4j.hub.FornaxHome;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelFolders;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The Hugging Face cache, model folders, token and fine-tune sets {@code fornax}'s own commands ({@code pull},
 * {@code list}, {@code info}, and those that load or remove a model) use, and why (#1261): the shared server's, as it
 * resolves them itself ({@link SharedLocations}, {@link FornaxHome#sharedSets}), so a model pulled is one the shared
 * server serves and {@code list} shows what it sees: its {@code model-cache} (the account's
 * {@code ~/.cache/huggingface} when no {@code shared-server.properties} names one), that cache's {@code token} file
 * ({@link SharedLocations#tokenFile}), its {@code model-dirs} and its fine-tune sets. The environment's
 * {@code HF_HUB_CACHE}, {@code HF_HOME}, {@code XDG_CACHE_HOME}, {@code HF_TOKEN}, {@code FORNAX_HOME} and
 * {@code FORNAX_MODEL_DIRS} don't move them: what is set and names another place is said once, as the shared server
 * says it ({@link SharedLocations#ignoredVariables}). Not {@code fornax server}, whose cache is the shared server's for
 * the shared data directory, and its environment's for another ({@link Server#shared}). The Hub, and whether to ask it,
 * are the shared server's {@code hub-endpoint} and {@code offline} where a config sets them (#1274), so a pull asks the
 * mirror the shared server does, or nothing on an air-gapped machine; but a command's own {@code HF_ENDPOINT} or
 * {@code HF_HUB_OFFLINE} wins, as a hub's builder's does for a server, being what this one command was asked to do.
 *
 * <p>Only where the shared server's can't be known, a config that isn't taken or an account whose home the OS can't
 * give, are the environment's used, as before #1261, with a warning: these commands start no server, and that one
 * wouldn't start.
 *
 * @param root       the cache, the hub folder itself
 * @param why        where it came from, as the commands say it: {@code shared-server.properties (<file>)} or
 *                   {@code the shared server's default}; for the environment's, {@code HF_HUB_CACHE},
 *                   {@code HF_HOME}, {@code XDG_CACHE_HOME} or {@code the default}
 * @param tokenFile  the shared model cache's token file; null for the environment's, whose token is found as before
 *                   ({@code HF_TOKEN}, else its {@code hf auth login} file)
 * @param folders    the shared server's model folders; null for the environment's ({@link ModelFolders#configured})
 * @param foldersWhy where the folders came from, as {@code why}: {@code shared-server.properties (<file>)},
 *                   {@code the shared server's default} or {@code FORNAX_MODEL_DIRS}
 * @param sets       the shared server's fine-tune sets ({@link FornaxHome#sharedSets}); null for
 *                   {@link FornaxHome#sets()}'s (the account's, or
 *                   {@code user.home}'s where the OS can't give the account's home)
 * @param note       what {@code fornax info} says of a config that isn't read ({@link #note}): the machine's,
 *                   skipped as another account made it, or a user's the machine's passes over; null for none
 * @param endpoint   the Hub a config names ({@link SharedLocations#hubEndpoint}); null for none, or where the
 *                   environment's {@code HF_ENDPOINT} wins, as it is set
 * @param offline    whether to ask the Hub nothing, as a config says it ({@link SharedLocations#offline}); null for
 *                   none, or where the environment's {@code HF_HUB_OFFLINE} wins, as it is set
 * @param hubWhy     where {@code endpoint} and {@code offline} came from, as {@code fornax info} says it; null for
 *                   neither
 * @param offlineWhy what makes {@code offline} true, as a refusal says it ({@link SharedLocations#offlineWhy}); null
 *                   when it isn't
 */
record CliCache(Path root, String why, Path tokenFile, List<Path> folders, String foldersWhy, Path sets, String note,
        java.net.URI endpoint, Boolean offline, String hubWhy, String offlineWhy) {
    /** The cache, its folders, sets and note, with the Hub and offline setting the environment's. */
    CliCache(Path root, String why, Path tokenFile, List<Path> folders, String foldersWhy, Path sets, String note) {
        this(root, why, tokenFile, folders, foldersWhy, sets, note, null, null, null, null);
    }

    /** Where a shared location that no config names came from, as the commands say it. */
    static final String SHARED_DEFAULT = "the shared server's default";

    /**
     * {@link #choose(Supplier, Function, Function, PrintStream)} with the shared server's sets
     * ({@link FornaxHome#sharedSets}).
     */
    static CliCache choose(Supplier<SharedLocations> shared, Function<String, String> env, PrintStream err) {
        return choose(shared, FornaxHome::sharedSets, env, err);
    }

    /**
     * The cache: {@code shared}'s locations, with the fine-tune sets {@code sets} gives for them; what {@code env},
     * the environment, names that they ignore is said on {@code err}, as a warning. A config that isn't taken, or an
     * account home that can't be found, is said on {@code err} too, and passed over for the environment's.
     */
    static CliCache choose(Supplier<SharedLocations> shared, Function<SharedLocations, Path> sets,
            Function<String, String> env, PrintStream err) {
        SharedLocations l;
        Path s;
        try {
            l = shared.get();
            s = sets.apply(l);
        } catch (IllegalStateException e) {
            err.println("[fornax] warning: " + e.getMessage() + "; using the cache the environment names");
            String variable = HfCache.rootVariable(env);
            return new CliCache(HfCache.root(env), variable != null ? variable : "the default", null, null,
                    ModelFolders.ENV, null, null);
        }
        String ignored = l.ignoredVariables(env::apply, s);
        if (ignored != null) err.println("[fornax] warning: " + ignored);
        boolean endpoint = !SharedLocations.DEFAULT.equals(l.hubEndpointFrom()) && unset(env, "HF_ENDPOINT"),
                offline = !SharedLocations.DEFAULT.equals(l.offlineFrom()) && unset(env, "HF_HUB_OFFLINE");
        List<String> hubWhy = new java.util.ArrayList<>();
        if (endpoint) hubWhy.add(SharedLocations.HUB_ENDPOINT + " from " + from(l.hubEndpointFrom()));
        if (offline) hubWhy.add(SharedLocations.OFFLINE + " = " + l.offline() + " from " + from(l.offlineFrom()));
        return new CliCache(l.hubCache(), from(l.modelCacheFrom()), l.tokenFile(), l.modelDirs(),
                from(l.modelDirsFrom()), s, note(l), endpoint ? l.hubEndpoint() : null,
                offline ? l.offline() : null, hubWhy.isEmpty() ? null : String.join("; ", hubWhy),
                offline ? l.offlineWhy() : null);
    }

    /**
     * What {@code fornax info} says of the configs: the machine's, skipped as no administrator was involved with it, or
     * taken from this account's copy as another program held it ({@link SharedLocations#machineConfigNote}), and the
     * user's, passed over ({@link SharedLocations#userConfigSkipped}); null for neither.
     */
    static String note(SharedLocations l) {
        if (l.machineConfigNote() == null) return l.userConfigSkipped();
        return l.userConfigSkipped() == null ? l.machineConfigNote() : l.machineConfigNote() + "; " + l.userConfigSkipped();
    }

    /** Whether {@code env} leaves {@code name} unset (or blank), so that a config's setting applies in its place. */
    private static boolean unset(Function<String, String> env, String name) {
        String v = env.apply(name);
        return v == null || v.isBlank();
    }

    /** A shared location's {@code from} as the commands say it. */
    private static String from(String from) {
        return SharedLocations.DEFAULT.equals(from) ? SHARED_DEFAULT : SharedLocations.FILE + " (" + from + ")";
    }

    /**
     * The hub for these commands: on this cache, and for the shared server's, with its token, folders and sets, and
     * the Hub and offline setting its config sets ({@link #endpoint}, {@link #offline}).
     */
    FornaxHub hub() {
        var b = FornaxHub.builder().cacheRoot(root);
        if (tokenFile != null) b.tokenFile(tokenFile);
        if (sets != null) b.sets(sets);
        if (folders != null) b.modelFolders(new ModelFolders(folders));
        if (endpoint != null) b.endpoint(endpoint);
        // offline only as the config says so: otherwise HF_HUB_OFFLINE, unset, is the hub's, which a Hub it can't
        // reach says to set, as this command's environment wins over the config
        if (Boolean.TRUE.equals(offline)) b.offline(true, offlineWhy);
        return b.build();
    }

    /** {@code root} (why), as a command's line about its cache ends. */
    String said() { return root + " (" + why + ")"; }
}
