package org.fornax4j.cli;

import org.fornax4j.cli.Args.UsageException;
import org.fornax4j.hub.Eviction;
import org.fornax4j.hub.EvictionPlan;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Part;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code fornax rm}: a catalogue model's files out of the Hugging Face cache, through {@link FornaxHub#evict}, or a
 * model's pulled by reference ({@code org/name[:file]}, as {@link FornaxHub#cachedSet} finds them). Models
 * share files, and removing one can take a file another downloaded model needs (ACE-Step turbo's are all in ACE-Step),
 * so {@link FornaxHub#planEviction} is asked first, and such a model is named and the user asked before anything goes.
 */
final class Remove {
    static final Set<String> FLAGS = Set.of("dry-run", "yes");

    static final String USAGE = """
            usage: fornax rm <alias | fine-tune | org/name[:file]> [--dry-run] [--yes]

              --dry-run   list each file it would delete and each model it would break; delete nothing
              --yes       don't ask before removing files another downloaded model needs

            Deletes the model's files from the Hugging Face cache, and any partial download of them, its optional
            parts' too (fornax pull <alias> --with ...: FLUX 3 Image Klein's prompt upsampler). A model pulled by
            reference goes the same way: org/name[:TAG] removes the files that reference names
            (unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M, or a file by its path), and org/name alone every file of that
            repo in the cache. A fine-tune pulled as <set>+<org/name>[:VARIANT] goes by that reference or its short
            name, its files, its saved set and its name too; the base's files it uses stay while the base has files of
            its own there. A file another downloaded model also uses is kept (ACE-Step's VAE, say) while that model
            has files of its own there. A model all of whose files this one shares (ace-step-turbo, removing ace-step)
            would lose them: rm names it and asks first, or without a terminal refuses unless given --yes. Files in
            FORNAX_MODEL_DIRS are never touched.""";

    static int run(Args a, FornaxHub hub, PrintStream out, BufferedReader in, boolean interactive) throws IOException {
        if (a.positional().size() != 1 || !a.options().isEmpty())
            throw new UsageException("give one alias or org/name[:file] (see fornax list)");
        ModelSet m = model(a.positional(0), hub);
        EvictionPlan plan = hub.planEviction(m);
        String breaks = plan.breaks().stream().map(Remove::name).collect(Collectors.joining(", "));
        String name = Listing.label(hub, m);   // a fine-tune with its short name, read before its manifest goes
        if (a.has("dry-run")) {
            out.println(name + ": would free " + Fmt.bytes(plan.bytes()) + " (" + plan.files().size() + " files and links)");
            for (Path f : plan.files()) out.println("  " + f);
            kept(plan.kept(), out);
            if (!breaks.isEmpty()) out.println("  would break, as they need some of these files: " + breaks);
            return 0;
        }
        if (!breaks.isEmpty() && !a.has("yes")) {
            boolean one = plan.breaks().size() == 1;
            String why = "removing " + m.id() + " also deletes files " + breaks + (one ? " needs, so it" : " need, so they")
                    + " would have to be pulled again.";
            if (!interactive) throw new Main.Failure(why + " See them with fornax rm " + m.id()
                    + " --dry-run; remove them anyway with --yes.");
            out.print(why + " Remove them? [y/N] ");
            out.flush();
            String answer = in.readLine();
            if (answer == null || !Set.of("y", "yes").contains(answer.strip().toLowerCase(Locale.ROOT))) {
                out.println("Nothing removed.");
                return 1;
            }
        }
        Eviction e = hub.evict(m);
        out.println(name + ": freed " + Fmt.bytes(e.bytesFreed()) + " (" + e.removed().size() + " files and links)");
        if (!breaks.isEmpty()) out.println("  " + breaks + " will need pulling again");
        kept(e.kept(), out);
        return 0;
    }

    /**
     * The catalogue set by its alias, with its optional groups ({@link ModelSet#includingAll}: no set would name their
     * files once it is gone), else what the cache has of the reference; a failure naming what rm takes.
     */
    static ModelSet model(String name, FornaxHub hub) throws IOException {
        var alias = hub.named(name);   // a catalogue set, or a fine-tune a pull kept
        if (alias.isPresent()) return alias.get().includingAll();
        var ref = ModelRef.tryParse(name).orElseThrow(() -> new Main.Failure("No alias " + name + "; fornax rm takes "
                + Models.aliases() + ", a fine-tune by its reference or short name (see fornax list), or a model pulled by reference, "
                + "as org/name[:file]."));
        try {
            return hub.cachedSet(ref).orElseThrow(() -> new Main.Failure(ref + " isn't in the Hugging Face cache (see fornax list)."));
        } catch (IllegalArgumentException e) { throw new Main.Failure(e.getMessage()); }
    }

    /**
     * A broken set as a person would restore it: its id, or for an optional group ({@link ModelSet#group}, id
     * {@code set+group}) the group of its set with the pull that brings it back.
     */
    static String name(ModelSet set) {
        if (set.fineTune() != null) return set.id();   // a fine-tune's + is its reference's, not an optional group's
        int plus = set.id().indexOf('+');
        if (plus < 0) return set.id();
        String base = set.id().substring(0, plus), group = set.id().substring(plus + 1);
        return base + "'s " + group + " (fornax pull " + base + " --with " + group + ")";
    }

    private static void kept(List<Part> kept, PrintStream out) {
        if (!kept.isEmpty()) out.println("  kept, as another downloaded model uses them: "
                + kept.stream().map(p -> p.primary().fileName()).collect(Collectors.joining(", ")));
    }
}
