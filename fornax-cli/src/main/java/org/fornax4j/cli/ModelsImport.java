package org.fornax4j.cli;

import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.ModelImport;
import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.cli.Args.UsageException;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ImportResult;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * {@code fornax models import <id> <file> [--pin]} (#1415): a model file on this machine put into the Hugging Face
 * cache, only as the bytes Fornax4j's catalogue pins for the model. Through the shared server when it is running
 * ({@code POST /v1/models/{id}/import}), so it is placed in that server's cache under its locks and, with
 * {@code --pin}, pinned there; else in-process, into the cache {@code fornax pull} fills ({@link CliCache}), which is
 * the shared server's.
 */
final class ModelsImport {
    private ModelsImport() {}

    static final Set<String> FLAGS = Set.of("pin");

    static final String USAGE = """
            usage: fornax models import <model> <file> [--pin]

              --pin   pin the model in the running server once it is in the cache (it stays loaded), whatever was found

            Puts a model file you have (one an app ships, say) into the Hugging Face cache, so fornax, the shared server
            and other apps find it without downloading it. <model> is a catalogue id (all-minilm-l6-v2) or a pinned
            reference to one of its files (org/name@<commit>:<file>): the file is placed only if its sha256 is the one
            Fornax4j's catalogue pins, else nothing is left of it. It is cloned where the cache's file system can
            (a reflink on Btrfs or XFS, a clone on APFS: it takes no room), else copied; never hard-linked, so your file
            stays your own.
            Through the shared server when it is running, into its cache; else into the cache fornax pull fills.
            Says what it found: written, present (in the cache already, nothing read), or wrong or other (something
            else in its place, left as it is: exit code 1).""";

    static int run(Args a, FornaxHub hub, Supplier<Optional<RunningServer>> running, PrintStream out, PrintStream err)
            throws IOException {
        if (a.positional().size() != 3 || !a.positional(0).equals("import") || !a.options().isEmpty())
            throw new UsageException("give import, a model and a file: fornax models import <model> <file> [--pin]");
        String id = a.positional(1);
        Path file;
        try { file = Path.of(a.positional(2)).toAbsolutePath().normalize(); }
        catch (InvalidPathException e) { throw new Main.Failure("not a path: " + a.positional(2)); }
        boolean pin = a.has("pin");
        Optional<RunningServer> server = running.get();
        if (server.isPresent()) return remote(server.get(), id, file, pin, out);
        if (pin) throw new Main.Failure("--pin pins the model in a running server, and none is running: start one"
                + " (fornax server), or leave --pin out to only put the file in the cache");
        ImportResult r = hub.importFile(hub.importable(id), file, n -> {});
        return told(r.set().id(), r.outcome(), r.message() + " (in " + hub.cacheRoot() + ")", out);
    }

    /** Through the server: its cache, its locks, its pin. Its refusals in its own words. */
    private static int remote(RunningServer s, String id, Path file, boolean pin, PrintStream out) {
        ModelImport m;
        try (Fornax f = Fornax.open(FornaxConfig.builder().server(s.url(), s.token().reveal()).build())) {
            m = f.importModel(id, file, pin);
        } catch (RuntimeException e) {
            throw new Main.Failure(e.getMessage() != null ? e.getMessage() : e.toString());
        }
        return told(m.id(), m.outcome(), m.message() + " (through the server at " + s.url() + ")"
                + (pin && m.model() != null && m.model().pinned() ? "; pinned" : ""), out);
    }

    /** "all-minilm-l6-v2: present: ..."; 0 where the cache has the model's bytes now, 1 where something else is in their place. */
    private static int told(String id, ModelImport.Outcome outcome, String message, PrintStream out) {
        out.println(id + ": " + outcome.name().toLowerCase(Locale.ROOT) + ": " + message);
        return outcome == ModelImport.Outcome.WRITTEN || outcome == ModelImport.Outcome.PRESENT ? 0 : 1;
    }
}
