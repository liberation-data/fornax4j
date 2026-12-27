package org.fornax4j.api.internal;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Which of a process's environment variables a process it starts is given: a list of what passes rather than of what
 * doesn't, as nobody can list the names an app's secrets, or its own settings, go by. Names that pass, families of
 * names (a prefix) that pass unless the name says it is a secret ({@code KEY}, {@code TOKEN}, ...), and on macOS
 * {@code __CF_USER_TEXT_ENCODING}, which macOS sets in each process; but never a name it excludes, even one of a family
 * that passes (the shared server's driver-loading variables, #1276). Windows' names have no case.
 *
 * <p>One mechanism, two lists: a worker process's ({@code WorkerEnvironment} in fornax-core) and the shared server's
 * launcher's ({@code SharedLocations#serverEnvironment}), whose contents differ.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 *
 * @param names    the names that pass, upper case for Windows' sake
 * @param families the prefixes whose names pass, but for a secret's
 * @param excluded the names that never pass, whatever {@code names} and {@code families} say, upper case for Windows'
 *                 sake
 */
public record EnvironmentAllowlist(Set<String> names, List<String> families, Set<String> excluded) {
    public EnvironmentAllowlist {
        names = Set.copyOf(names);
        families = List.copyOf(families);
        excluded = Set.copyOf(excluded);
    }

    /** The names and families, excluding none. */
    public EnvironmentAllowlist(Set<String> names, List<String> families) { this(names, families, Set.of()); }

    /** What says that a family's variable is a secret all the same: NVIDIA_API_KEY, LLAMA_API_KEY. */
    private static final List<String> SECRET = List.of("KEY", "TOKEN", "SECRET", "PASS", "CRED", "AUTH");

    /** The variable macOS sets in each process, the started one's too: the user id and text encoding. */
    private static final String MAC_TEXT_ENCODING = "__CF_USER_TEXT_ENCODING";

    /** Whether the variable passes on this OS ({@code os.name}). */
    public boolean passes(String name) {
        String os = System.getProperty("os.name", "");
        return passes(name, os.startsWith("Windows"), os.startsWith("Mac"));
    }

    /** Whether the variable passes on Windows ({@code windows}), macOS ({@code mac}) or another OS (neither). */
    public boolean passes(String name, boolean windows, boolean mac) {
        String n = windows ? name.toUpperCase(Locale.ROOT) : name;
        if (excluded.contains(n)) return false;
        if (names.contains(n)) return true;
        // that name only, and not elsewhere
        if (mac && n.equals(MAC_TEXT_ENCODING)) return true;
        return families.stream().anyMatch(n::startsWith) && SECRET.stream().noneMatch(n.toUpperCase(Locale.ROOT)::contains);
    }

    /** Removes from {@code env} every variable that doesn't pass on this OS. */
    public void keep(Map<String, String> env) { env.keySet().removeIf(n -> !passes(n)); }
}
