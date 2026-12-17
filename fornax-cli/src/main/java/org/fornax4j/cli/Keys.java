package org.fornax4j.cli;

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
 * {@code fornax server keys}: the named keys a server started with {@code --keys FILE} takes ({@link ApiKeys}). A key
 * is printed once, as it is made, to stdout alone, so that {@code KEY=$(fornax server keys add laptop)} keeps it out
 * of the terminal; nothing else this prints (a list, a message, an error) has a key or a hash in it.
 */
final class Keys {
    private Keys() {}

    /** Where the file is when {@code --file} isn't given: the server's {@code --keys} default too. */
    static final String ENV = "FORNAX_KEYS_FILE";

    static final Set<String> OPTIONS = Set.of("file");

    static final String USAGE = """
            usage: fornax server keys add NAME [--file FILE]
                   fornax server keys revoke NAME [--file FILE]
                   fornax server keys list [--file FILE]

            The API keys a server started with --keys FILE takes. The file holds each key's name, its SHA-256 and
            the day it was made, never the key: add prints the key once, to stdout. A server re-reads the file at most
            once a second, so a key added or revoked works or stops within a second, with no restart (a request
            already under way, such as a long streaming chat, runs to its end). Keep FILE in a directory only you can
            write, such as ~/.config/fornax: add and revoke refuse one others may write or you don't own, and a FILE
            that is a symbolic link. Run them as the file's owner. Keep FILE private too: it lets no one in, but its
            reader could pass for the server to clients that check its attestation.

              add NAME       make a key called NAME (1 to 64 of a-z 0-9 . _ -; not "default", which is
                             --api-key's, nor starting fxk_), add it to the file (made, readable by you
                             alone, if missing), and print it
              revoke NAME    remove NAME's key
              list           the keys' names and the days they were made
              --file FILE    the keys file (default FORNAX_KEYS_FILE, if set)

            KEY=$(fornax server keys add laptop --file ~/.config/fornax/keys)
            fornax server --host 0.0.0.0 --keys ~/.config/fornax/keys""";

    static int run(Args a, String envFile, PrintStream out, PrintStream err) throws IOException {
        String command = a.positional(0);
        if (command == null) throw new UsageException("add, revoke or list?");
        List<String> rest = a.rest(1);
        String fileName = a.option("file", Server.blankAsNone(envFile));
        if (fileName == null || fileName.isBlank())
            throw new UsageException("which keys file? Pass --file FILE (or set " + ENV + ")");
        Path file = Path.of(fileName);
        switch (command) {
            case "add" -> {
                String name = oneName(rest, "add");
                Secret key = ApiKeys.create(file, name);
                out.println(key.reveal());   // the one place it is shown, on purpose
                out.flush();
                if (out.checkError()) {   // nobody saw it: a key no one has would stay usable, so take it out again
                    ApiKeys.revoke(file, name);
                    throw new Main.Failure("couldn't print the key (is stdout closed?), so it wasn't added");
                }
                err.println("Shown once: store it now.");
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
                    out.println(String.format(java.util.Locale.ROOT, "%-" + width + "s  created %s", k.name(), k.created()));
                return 0;
            }
            default -> throw new UsageException("add, revoke or list");   // what was given isn't echoed: it could be a pasted key
        }
    }

    /** The NAME after add or revoke, checked before the file is touched; never echoed, as it may be a key pasted by mistake. */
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
        return new Main.Failure("there is no keys file at " + Fmt.name(file.toString()) + " (fornax server keys add NAME makes one)");
    }
}
