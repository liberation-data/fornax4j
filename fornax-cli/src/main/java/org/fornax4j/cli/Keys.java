package org.fornax4j.cli;

import org.fornax4j.api.Priority;
import org.fornax4j.api.Secret;
import org.fornax4j.cli.Args.UsageException;
import org.fornax4j.server.ApiKeys;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * {@code fornax key}, and its older name {@code fornax server keys}: the named keys a server started with
 * {@code --keys FILE} takes ({@link ApiKeys}), each with the class its requests run at when they ask for none, if it
 * has one. A key is printed once, as it is made, to stdout alone, so that {@code KEY=$(fornax key create laptop)} keeps
 * it out of the terminal; nothing else this prints (a list, a message, an error) has a key or a hash in it.
 */
final class Keys {
    private Keys() {}

    /** Where the file is when {@code --file} isn't given: the server's {@code --keys} default too. */
    static final String ENV = "FORNAX_KEYS_FILE";

    static final Set<String> OPTIONS = Set.of("file", "priority", "name");

    static final String USAGE = """
            usage: fornax key create NAME [--priority CLASS] [--file FILE]
                   fornax key set NAME --priority CLASS [--file FILE]
                   fornax key revoke NAME [--file FILE]
                   fornax key list [--file FILE]

            The API keys a server started with --keys FILE takes. fornax server keys is the same command, by its older
            name, and add the same as create. The file holds each key's name, its SHA-256, the day it was made and its
            priority, never the key: create prints the key once, to stdout. A server re-reads the file at most once a
            second, so a key created, changed or revoked works, changes or stops within a second, with no restart (a
            request already under way, such as a long streaming chat, runs to its end). Keep FILE in a directory only
            you can write, such as ~/.config/fornax: create, set and revoke refuse one others may write or you don't
            own, and a FILE that is a symbolic link. Run them as the file's owner. Keep FILE private too: it lets no
            one in, but its reader could pass for the server to clients that check its attestation.

              create NAME      make a key called NAME (1 to 64 of a-z 0-9 . _ -; not "default", which is
                               --api-key's, nor starting fxk_), add it to the file (made, readable by you
                               alone, if missing), and print it; --name NAME names it too
              set NAME         change NAME's --priority
              revoke NAME      remove NAME's key
              list             the keys' names, the days they were made, and their priorities
              --priority CLASS live, interactive or batch: the class the key's requests run at when they send
                               no X-Fornax-Priority (it lowers their calls' own classes, never raises them);
                               none, for set, takes it away. Without one, each call runs at its own kind's
              --file FILE      the keys file (default FORNAX_KEYS_FILE, if set)

            KEY=$(fornax key create mail-indexer --priority batch --file ~/.config/fornax/keys)
            fornax server --host 0.0.0.0 --keys ~/.config/fornax/keys""";

    static int run(Args a, String envFile, PrintStream out, PrintStream err) throws IOException {
        String command = a.positional(0);
        if (command == null) throw new UsageException("create, set, revoke or list?");
        List<String> rest = a.rest(1);
        String fileName = a.option("file", Server.blankAsNone(envFile));
        if (fileName == null || fileName.isBlank())
            throw new UsageException("which keys file? Pass --file FILE (or set " + ENV + ")");
        Path file = Path.of(fileName);
        boolean creating = command.equals("create") || command.equals("add");
        if (!creating && a.option("name", null) != null) throw new UsageException("only create takes --name");
        if (!creating && !command.equals("set") && a.option("priority", null) != null)
            throw new UsageException("only create and set take --priority");
        switch (command) {
            case "create", "add" -> {
                String name = oneName(withName(rest, a.option("name", null)), command);
                Priority priority = priority(a.option("priority", null), false);
                Secret key = ApiKeys.create(file, name, priority);
                out.println(key.reveal());   // the one place it is shown, on purpose
                out.flush();
                if (out.checkError()) {   // nobody saw it: a key no one has would stay usable, so take it out again
                    ApiKeys.revoke(file, name);
                    throw new Main.Failure("couldn't print the key (is stdout closed?), so it wasn't added");
                }
                err.println("Shown once: store it now.");
                return 0;
            }
            case "set" -> {
                String name = oneName(rest, "set");
                String given = a.option("priority", null);
                if (given == null) throw new UsageException("set takes --priority live, interactive, batch or none");
                Priority priority = priority(given, true);
                try { ApiKeys.setPriority(file, name, priority); }
                catch (NoSuchFileException e) { throw missing(file); }
                out.println(name + "'s requests run at " + (priority == null ? "their calls' own classes" : priority.wire())
                        + " when they ask for none (a server using " + Fmt.name(fileName) + " takes it within a second)");
                return 0;
            }
            case "revoke" -> {
                String name = oneName(rest, "revoke");
                try { ApiKeys.revoke(file, name); }
                catch (NoSuchFileException e) { throw missing(file); }
                out.println("revoked " + name + " (a server using " + Fmt.name(fileName) + " refuses it within a second)");
                return 0;
            }
            case "list" -> {
                if (!rest.isEmpty()) throw new UsageException("list takes no names");
                List<ApiKeys.Entry> keys;
                try { keys = ApiKeys.list(file); }
                catch (NoSuchFileException e) { throw missing(file); }
                if (keys.isEmpty()) {
                    err.println("no keys in " + Fmt.name(fileName) + ": a server using it refuses every request");
                    return 0;
                }
                int width = keys.stream().mapToInt(k -> k.name().length()).max().orElse(0);
                for (var k : keys)
                    out.println(String.format(java.util.Locale.ROOT, "%-" + width + "s  created %s%s", k.name(), k.created(),
                            k.priority() == null ? "" : "  priority " + k.priority().wire()));
                return 0;
            }
            // what was given isn't echoed: it could be a pasted key
            default -> throw new UsageException("create, set, revoke or list");
        }
    }

    /** create's NAME, as a positional or {@code --name NAME}, the design's spelling: not both. */
    private static List<String> withName(List<String> rest, String option) {
        if (option == null) return rest;
        if (!rest.isEmpty()) throw new UsageException("give NAME once: as itself, or as --name NAME");
        return List.of(option);
    }

    /**
     * {@code --priority}'s class: null when not given, or, where {@code none} is allowed (set), for none. Never echoed,
     * as a name isn't.
     */
    private static Priority priority(String given, boolean noneAllowed) {
        if (given == null || noneAllowed && given.equals("none")) return null;
        try { return ApiKeys.keyPriority(given); }
        catch (IllegalArgumentException e) {
            throw new UsageException("--priority is live, interactive or batch" + (noneAllowed ? ", or none" : ""));
        }
    }

    /** The NAME after create, set or revoke, checked before the file is touched; never echoed, as it may be a key pasted by mistake. */
    private static String oneName(List<String> rest, String command) {
        if (rest.size() != 1) throw new UsageException(command + " takes one NAME");
        String name = rest.get(0);
        if (name.equals(ApiKeys.DEFAULT_NAME)) throw new UsageException("the name default is --api-key's; choose another");
        if (!ApiKeys.validName(name))
            throw new UsageException("a key's name is 1 to 64 of a-z 0-9 . _ - , starting with a letter or digit, and not with "
                    + ApiKeys.PREFIX);
        return name;
    }

    private static Main.Failure missing(Path file) {
        return new Main.Failure("there is no keys file at " + Fmt.name(file.toString()) + " (fornax key create NAME makes one)");
    }
}
