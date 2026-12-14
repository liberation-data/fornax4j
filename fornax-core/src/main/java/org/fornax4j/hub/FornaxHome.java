package org.fornax4j.hub;

import org.fornax4j.HfCache;

import java.nio.file.Path;
import java.util.function.UnaryOperator;

/**
 * Fornax4j's own folder, where it keeps what is its own rather than a model's files (those are in the Hugging Face
 * cache): the fine-tune sets {@code fornax pull} assembles ({@link FineTunes}), under {@code sets/}. The same folder the
 * installer puts the versions of {@code fornax} in ({@code website/public/install.sh}), so that one folder holds
 * everything of Fornax4j's but the weights, and deleting it uninstalls it.
 */
public final class FornaxHome {
    private FornaxHome() {}

    /**
     * The system property, then environment variable, that name the folder, as {@link ModelFolders#PROPERTY} and
     * {@link ModelFolders#ENV} name model folders: the property for an app, or a test, that can't set its environment.
     */
    public static final String PROPERTY = "fornax.home", ENV = "FORNAX_HOME";

    /**
     * {@value #PROPERTY}, else {@value #ENV}, else {@code $XDG_DATA_HOME/fornax}, else {@code ~/.local/share/fornax}, as
     * the installer has it, on macOS too (a leading {@code ~} is the home directory).
     */
    public static Path root() { return root(System.getProperty(PROPERTY), System::getenv, System.getProperty("user.home")); }

    /** {@link #root()} from these values: the property's (null for none), the environment, and the home directory. */
    static Path root(String property, UnaryOperator<String> env, String userHome) {
        if (property != null && !property.isBlank()) return HfCache.expandHome(property);
        String home = env.apply(ENV);
        if (home != null && !home.isBlank()) return HfCache.expandHome(home);
        String data = env.apply("XDG_DATA_HOME");
        return (data != null && !data.isBlank() ? HfCache.expandHome(data) : Path.of(userHome, ".local", "share")).resolve("fornax");
    }

    /** Where the fine-tune sets are kept: {@code sets/} in {@link #root()}. */
    public static Path sets() { return root().resolve("sets"); }
}
