package org.fornax4j.hub;

import org.fornax4j.hub.ModelSet.FineTune;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;
import org.fornax4j.hub.RepoIndex.RepoFile;
import org.fornax4j.hub.RepoIndex.RepoInfo;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Matches a fine-tune's repo to its base set's parts and checks each part, all from the Hub's file list and the files'
 * headers, before anything is downloaded ({@link FornaxHub#fineTune}). No model's name is known to it: a part's role says
 * which of ComfyUI's folders it is in ({@link ModelFolders#folders}), at any depth ({@code split/vae/},
 * {@code split_files/vae/}), and its header which of two roles that share a folder it is (a video and an audio VAE in
 * {@code vae/}). A repo without ComfyUI's folders has each file matched to a role by its header alone.
 *
 * <ol>
 *   <li>The repo's file list at the revision, which pins the commit: its GGUF and safetensors files, but a LoRA's and a
 *       sharded checkpoint's, which no part is, and a path no part can have ({@code ..}, absolute), never asked for.</li>
 *   <li>Each file's roles: those of the base's parts whose folders it is in. A file in one role's folders only is that
 *       role's; one in several's (or any, in a repo without the folders) is read, and is the first role whose base part it
 *       fits. In the folders, a file that fits none is refused, naming the tensor that differs; without them, it is no
 *       part and is passed over.</li>
 *   <li>Each role's files are a table ({@link PartFiles}), from which its part is chosen and every refusal and command
 *       a refusal suggests is read: a variant picks the files of its precision; files in several precisions ask for a
 *       variant, listing those that settle it; files of one precision are told apart by their headers, or the base's
 *       part is offered. Each command suggested, run, settles the part or is refused for it again.</li>
 *   <li>Each part chosen is checked against the base's: its header, by a {@code Range} request, against the base's,
 *       read from disk when the base has it there, else from the Hub the same way. Every part that doesn't fit (and
 *       every part none of whose files does, and a file in a folder several roles share that fits none of them) is
 *       said in one refusal, with one pull that takes the base's for all of them, offered and never taken unasked.
 *       Only where the repo has no other part is such a file refused on its own, before anything else.</li>
 * </ol>
 * A role the repo has no file for, and one kept ({@code --keep}), is the base's part.
 */
final class FineTuneResolver {
    /** A sharded file's name ({@code -00001-of-00003}): no part is several files. */
    private static final Pattern SHARD = Pattern.compile(".*-\\d{5}-of-\\d{5}\\.[A-Za-z]+");

    private final FornaxHub hub;
    private final RepoIndex index;
    /** Headers read for this resolution, by repo, commit and path: a base's VAE is read once for two files. */
    private final Map<String, Optional<PartHeader>> headers = new HashMap<>();

    FineTuneResolver(FornaxHub hub, RepoIndex index) {
        this.hub = hub;
        this.index = index;
    }

    /**
     * The fine-tune {@code ref} names, of {@code base}, with the roles {@code keep} names taken from the base. Nothing is
     * downloaded: the Hub is asked for the repo's file list and for headers.
     *
     * @throws IllegalArgumentException for a base no fine-tune can be of, a role to keep the base hasn't, a repo with no
     *         part of the base's, a role with several files the variant doesn't settle (naming them), or a part that
     *         doesn't fit its base's (naming it and the first tensor that differs)
     * @throws HubException as the Hub refuses the repo, a revision or a file, and offline
     */
    ModelSet resolve(FineTuneRef ref, ModelSet base, Collection<String> keep) throws IOException {
        FineTunePlan plan = plan(ref, base, keep, false);
        if (plan.refusal() != null) throw new IllegalArgumentException(plan.refusal().message());
        return plan.set();
    }

    /**
     * What {@link #resolve} would assemble, or why it can't, as a {@link FineTunePlan}: each role's candidate files, the
     * one chosen, and a refusal (several variants, none of the variant, a misfit, no part at all) returned rather than
     * thrown. Nothing is downloaded. {@code checkAll}: every candidate's header is read and held to the base's, so each
     * says whether it fits; else only those the plan needs (the chosen ones, and those whose folder several roles share).
     *
     * @throws IllegalArgumentException for a base no fine-tune can be of, or a role to keep the base hasn't
     * @throws HubException as the Hub refuses the repo, a revision or a file, and offline
     */
    FineTunePlan plan(FineTuneRef ref, ModelSet base, Collection<String> keep, boolean checkAll) throws IOException {
        if (!FineTunes.KINDS.contains(base.kind()) || base.parts().size() < 2)
            throw new IllegalArgumentException(base.id() + " is " + base.kind().aNoun() + " of " + base.parts().size()
                    + " part" + (base.parts().size() == 1 ? "" : "s") + "; a fine-tune is run as a set of a multi-part image or video "
                    + "model's (" + String.join(", ", hub.catalogue().stream().filter(m -> FineTunes.KINDS.contains(m.kind())
                    && m.parts().size() > 1).map(ModelSet::id).toList()) + ")");
        List<String> roles = base.parts().stream().map(Part::role).toList();
        for (String k : keep)
            if (!roles.contains(k)) throw new IllegalArgumentException(base.id() + " has no part " + k + " to keep; its parts are "
                    + String.join(", ", roles));
        FineTuneRef named = ref.withBase(base.id());
        String revision = ref.revision() == null ? "main" : ref.revision();
        RepoInfo info = index.info(ref.repo(), revision);
        String commit = info.commit();
        List<RepoFile> weights = info.files().stream().filter(f -> PartHeader.isWeights(f.path()) && Source.isRepoPath(f.path()))
                .filter(f -> !SHARD.matcher(GgufFiles.name(f.path())).matches())
                .filter(f -> !ModelFolders.folderOf(f.path()).map(d -> d.equals("loras")).orElse(false)).toList();
        boolean foldered = weights.stream().anyMatch(f -> ModelFolders.folderOf(f.path()).isPresent());

        Map<String, List<RepoFile>> byRole = new LinkedHashMap<>(), listed = new LinkedHashMap<>();
        for (String r : roles) { byRole.put(r, new ArrayList<>()); listed.put(r, new ArrayList<>()); }
        // each file's fit to a role's base part, once read: "" where it fits, else why not
        Map<String, String> fit = new HashMap<>();
        FineTunePlan.Refusal refusal = null;
        // the first file in the folders that fits none of its roles, and those roles: refused once every file is placed
        RepoFile unfit = null;
        List<String> unfitRoles = null;
        for (RepoFile f : weights) {
            List<String> candidates = roles(f, base, foldered);
            if (candidates.isEmpty()) continue;
            if (candidates.size() == 1) { byRole.get(candidates.get(0)).add(f); listed.get(candidates.get(0)).add(f); continue; }
            Optional<String> role = classify(ref.repo(), commit, f, base, candidates, fit);
            if (role.isPresent()) {
                byRole.get(role.get()).add(f);
                listed.get(role.get()).add(f);
            } else if (foldered && !keep.containsAll(candidates)) {
                // in the folders, a file that fits none of its roles is refused, unless every one of them is kept: then
                // no file of the folder is taken, so a misfit there is passed over as --keep says
                if (unfit == null) { unfit = f; unfitRoles = candidates; }
                for (String r : candidates) listed.get(r).add(f);
            }   // without the folders, it is no part, and is passed over
        }
        // each role's files before --keep empties its own: a choice's variant is the word that picks it out of these
        Map<String, List<RepoFile>> matched = new LinkedHashMap<>();
        byRole.forEach((r, files) -> matched.put(r, List.copyOf(files)));
        // the roles the repo has a part for: a pull that takes the base's for all of them leaves nothing of it
        List<String> present = matched.keySet().stream().filter(r -> !matched.get(r).isEmpty()).toList();
        // said with the other parts that don't fit, below, so that one pull takes the base's for all of them; alone
        // where the repo has no other part, as a pull taking the base's would leave nothing of it
        String unfitLines = unfit == null ? null : ref.repo() + " " + unfit.path() + " fits none of " + base.id() + "'s "
                + String.join(", ", unfitRoles) + ".\n" + "Against its " + unfitRoles.get(0) + ": "
                + fit.get(key(unfitRoles.get(0), unfit)) + ".\n";
        for (String k : keep) byRole.get(k).clear();

        if (unfit != null && byRole.values().stream().allMatch(List::isEmpty))
            refusal = new Misfits().add(unfitRoles, unfitLines).refusal(ref, keep, present);
        if (refusal == null && byRole.values().stream().allMatch(List::isEmpty))
            refusal = new FineTunePlan.Refusal(FineTunePlan.Refusal.NO_PARTS, ref.repo() + " has no part of " + base.id()
                    + (keep.isEmpty() ? "" : " but those kept")
                    + ": none of its files is in a ComfyUI folder of " + base.id() + "'s parts ("
                    + String.join(", ", roles.stream().filter(r -> !ModelFolders.folders(r).isEmpty())
                    .map(r -> r + ": " + String.join("/, ", ModelFolders.folders(r)) + "/").toList())
                    + "), or fits one of them");

        // each part's files as a table, from which every choice and refusal below is read (PartFiles)
        Map<String, PartFiles> tables = new LinkedHashMap<>();
        byRole.forEach((r, files) -> tables.put(r, new PartFiles(r, files)));
        if (refusal == null && ref.variant() != null
                && tables.values().stream().allMatch(t -> t.matching(ref.variant()).isEmpty()))
            refusal = new FineTunePlan.Refusal(FineTunePlan.Refusal.NO_VARIANT, "No part of " + ref.repo() + " is "
                    + ref.variant() + ". " + listing(ref, base, tables, asked(tables, Map.of()).variants()) + "\n"
                    + namePull(named, keep, present, asked(tables, Map.of())) + "Nothing was downloaded.");
        Map<String, RepoFile> chosen = new LinkedHashMap<>();
        Map<String, PartFiles.Decision> unsettled = new LinkedHashMap<>();
        // each part none of whose files of the variant fits, by role: said with those chosen that don't fit, below
        Map<String, String> noneFits = new LinkedHashMap<>();
        for (PartFiles t : tables.values()) {
            if (t.rows().isEmpty()) continue;
            Part own = base.part(t.role()).orElseThrow();
            PartFiles.Decision d = t.decide(ref.variant(), f -> check(ref.repo(), commit, f, own, base.engine(), fit));
            switch (d.kind()) {
                case CHOSEN -> chosen.put(t.role(), d.files().get(0));
                case NONE_FITS -> noneFits.put(t.role(), misfitLines(ref, base, t.role(), d.files().get(0), d.why()));
                case ASK_VARIANT, UNTELLABLE -> unsettled.put(t.role(), d);
            }
        }
        if (refusal == null && !unsettled.isEmpty())
            refusal = new FineTunePlan.Refusal(FineTunePlan.Refusal.SEVERAL_VARIANTS, several(ref, named, base, keep, present, tables, unsettled));

        if (refusal == null) {
            // nothing is downloaded until every part is checked; each that doesn't fit (a file in a folder of several
            // roles that fits none, none of a part's files, or the one chosen) is said, in the base's order, and one
            // pull takes the base's for all of them
            Misfits misfits = new Misfits();
            for (String r : roles) {
                if (unfit != null && r.equals(unfitRoles.get(0))) misfits.add(unfitRoles, unfitLines);
                String lines = noneFits.get(r);
                RepoFile c = chosen.get(r);
                if (lines == null && c != null) {
                    String why = check(ref.repo(), commit, c, base.part(r).orElseThrow(), base.engine(), fit);
                    if (!why.isEmpty()) lines = misfitLines(ref, base, r, c, why);
                }
                if (lines != null) misfits.add(List.of(r), lines);
            }
            if (!misfits.isEmpty()) refusal = misfits.refusal(ref, keep, present);
        }
        if (checkAll)
            for (var e : listed.entrySet())
                for (RepoFile f : e.getValue()) check(ref.repo(), commit, f, base.part(e.getKey()).orElseThrow(), base.engine(), fit);

        List<FineTunePlan.RoleChoices> out = new ArrayList<>();
        for (String r : roles) {
            List<FineTunePlan.Choice> choices = new ArrayList<>();
            for (RepoFile f : listed.get(r)) {
                String why = fit.get(key(r, f));
                choices.add(new FineTunePlan.Choice(ref.repo(), f.path(), f.size() >= 0 ? f.size() : null,
                        PartFacts.named(f.path()).precision(), why == null ? null : why.isEmpty(),
                        why == null || why.isEmpty() ? null : why, new PartFiles(r, matched.get(r)).variant(f)));
            }
            RepoFile c = chosen.get(r);
            out.add(new FineTunePlan.RoleChoices(r, choices, c == null ? null : c.path(), keep.contains(r)));
        }
        ModelSet set = null;
        if (refusal == null) {
            Map<String, Source> sources = new LinkedHashMap<>();
            chosen.forEach((role, f) -> sources.put(role, new Source(ref.repo(), f.path(), commit, f.sha256())));
            FineTune ft = new FineTune(base.id(), ref.repo(), ref.revision(), commit, ref.variant(),
                    roles.stream().filter(keep::contains).toList());
            set = FineTunes.assemble(base, ft, sources);
        }
        return new FineTunePlan(named, base, commit, out, set, refusal, info.license(), info.gated());
    }

    /** The key a file's fit to a role is kept under. */
    private static String key(String role, RepoFile f) { return role + "\n" + f.path(); }

    /**
     * The roles a file may be in: in the folders, those of the base's parts whose ComfyUI folders the file is in; without
     * them, every part that has a ComfyUI folder at all (a tokenizer's or a config's has none). A projector GGUF is only
     * ever in an {@code mmproj} role, and nothing else is.
     */
    private static List<String> roles(RepoFile f, ModelSet base, boolean foldered) {
        Optional<String> folder = ModelFolders.folderOf(f.path());
        if (foldered && folder.isEmpty()) return List.of();
        // a projector (mmproj-*.gguf, beside a text encoder's GGUF) is only ever a set's projector, never its text encoder
        boolean projector = GgufFiles.isGguf(f.path()) && GgufFiles.isAuxiliary(f.path());
        return base.parts().stream().map(Part::role).filter(r -> r.equals("mmproj") == projector).filter(r -> foldered
                ? ModelFolders.folders(r).contains(folder.get()) : !ModelFolders.folders(r).isEmpty()).toList();
    }

    /**
     * The role of a file several roles could have, by its header: the first whose base part it fits; empty for one that
     * fits none, each role's reason kept in {@code fit} ({@link #check}).
     */
    private Optional<String> classify(String repo, String commit, RepoFile f, ModelSet base, List<String> roles,
                                      Map<String, String> fit) throws IOException {
        for (String r : roles) if (check(repo, commit, f, base.part(r).orElseThrow(), base.engine(), fit).isEmpty()) return Optional.of(r);
        return Optional.empty();
    }

    /**
     * Why the repo's file can't stand in for the base's part, by their headers; "" when it can. Kept in {@code fit} by
     * role and path, so a file is read and held to a role once.
     */
    private String check(String repo, String commit, RepoFile f, Part own, String engine, Map<String, String> fit)
            throws IOException {
        String k = key(own.role(), f), known = fit.get(k);
        if (known != null) return known;
        String why = check(repo, commit, f, own, engine).orElse("");
        fit.put(k, why);
        return why;
    }

    /**
     * Why the repo's file can't stand in for the base's part, by their headers; empty when it can. A GGUF's names are
     * held to the limit of {@code engine}, the set's, which loads it ({@link GgufHeader#nameLimit}).
     */
    private Optional<String> check(String repo, String commit, RepoFile f, Part own, String engine) throws IOException {
        Optional<PartHeader> theirs = header(repo, commit, f.path());
        if (theirs.isEmpty()) return Optional.of("its header can't be read as a GGUF's or a safetensors file's");
        Optional<String> tooLong = GgufHeader.nameTooLong(theirs.get().longestName, engine);
        if (tooLong.isPresent()) return tooLong;
        Optional<PartHeader> base = baseHeader(own);
        if (base.isEmpty()) return Optional.of("the base's " + own.role() + "'s header can't be read to hold it to");
        return theirs.get().mismatch(base.get(), ModelFolders.folders(own.role()).contains("text_encoders"));
    }

    /** The base part's header: from its file where the base has it on disk, else from the Hub. */
    private Optional<PartHeader> baseHeader(Part own) throws IOException {
        Optional<Path> onDisk = hub.find(own);
        if (onDisk.isPresent()) return PartHeader.read(onDisk.get());
        Source s = own.primary();
        return header(s.repo(), s.revision(), s.file());
    }

    private Optional<PartHeader> header(String repo, String revision, String path) throws IOException {
        String key = repo + "@" + revision + "/" + path;
        Optional<PartHeader> h = headers.get(key);
        if (h == null) {
            h = PartHeader.read(index, repo, revision, path);
            headers.put(key, h);
        }
        return h;
    }

    /**
     * The parts of a plan that don't fit, gathered as they are found in the base's order: each one's lines, and the
     * roles whose base part would take its place. The one {@link FineTunePlan.Refusal#MISFIT} refusal is made from this
     * alone: its lines, its {@code --keep} ({@link #keeping}) and its words ({@link FineTunes#insteadWords}, as
     * {@link FineTuneOffer.Option#keptInsteadWords} says them), so they can't tell different stories.
     */
    private static final class Misfits {
        private final StringBuilder lines = new StringBuilder();
        private final Set<String> roles = new LinkedHashSet<>();

        Misfits add(Collection<String> roles, String lines) {
            this.lines.append(lines);
            this.roles.addAll(roles);
            return this;
        }

        boolean isEmpty() { return roles.isEmpty(); }

        FineTunePlan.Refusal refusal(FineTuneRef ref, Collection<String> kept, Collection<String> present) {
            return new FineTunePlan.Refusal(FineTunePlan.Refusal.MISFIT,
                    lines + keepBase(ref, kept, roles, present) + "Nothing was downloaded.", keeping(kept, roles, present));
        }
    }

    /** That the repo's file doesn't fit in place of the base's part, and why, as its header says. */
    private static String misfitLines(FineTuneRef ref, ModelSet base, String role, RepoFile f, String why) {
        return ref.repo() + " " + f.path() + " doesn't fit in place of " + base.id() + "'s " + role + ".\n"
                + "Its header: " + why + ".\n";
    }

    /**
     * The lines that say how to take the base's {@code roles} instead: the pull with {@code --keep}, on a line of its own,
     * keeping the roles {@code kept} already keeps as well, so that it is the whole command to run. Where those are
     * every role the repo has a part for ({@code present}), that pull would be refused as having no part, so it is said
     * instead that nothing of the repo would be left. The words name only the roles not kept already: of a VAE that fits
     * neither VAE role, with the VAE kept, only the audio VAE is added ({@link FineTuneOffer.Option#keptInsteadWords}).
     */
    private static String keepBase(FineTuneRef ref, Collection<String> kept, Collection<String> roles, Collection<String> present) {
        List<String> all = keeping(kept, roles, present);
        String words = FineTunes.insteadWords(roles, kept);
        if (all.isEmpty()) return "Taking the base's " + words + " instead would leave nothing of " + ref.repo() + " to run.\n";
        return "To use the base's " + words + " instead (" + FineTunes.MAY_DIFFER + "):\n"
                + ARROW + "fornax pull " + ref + " --keep " + String.join(",", all) + "\n";
    }

    /**
     * The roles of the pull that takes the base's {@code roles} as well as those {@code kept} keeps already
     * ({@link FineTunePlan.Refusal#keep}); empty where they are every role the repo has a part for ({@code present}).
     */
    private static List<String> keeping(Collection<String> kept, Collection<String> roles, Collection<String> present) {
        Set<String> all = new LinkedHashSet<>(kept);
        all.addAll(roles);
        return all.containsAll(present) ? List.of() : List.copyOf(all);
    }

    /** What starts the line of a command to run, in a refusal. */
    static final String ARROW = "→ ";

    /**
     * Why a plan can't choose, from each unsettled part's {@link PartFiles.Decision}: the parts a variant settles (files
     * in several precisions), with every part and the pull to name one; then each part no variant settles (files of one
     * precision whose headers all fit), with its files, and the pull that takes the base's instead.
     */
    private static String several(FineTuneRef ref, FineTuneRef named, ModelSet base, Collection<String> keep,
                                  Collection<String> present, Map<String, PartFiles> tables, Map<String, PartFiles.Decision> unsettled) {
        StringBuilder b = new StringBuilder();
        List<String> told = unsettled.entrySet().stream().filter(e -> e.getValue().kind() == PartFiles.Decision.Kind.ASK_VARIANT)
                .map(Map.Entry::getKey).toList();
        List<String> untold = unsettled.keySet().stream().filter(r -> !told.contains(r)).toList();
        Asked asked = asked(tables, unsettled);
        if (!told.isEmpty()) {
            boolean noneOfIt = ref.variant() == null || told.stream().allMatch(r -> tables.get(r).matching(ref.variant()).isEmpty());
            b.append(ref.repo()).append(" has ").append(String.join(" and ", told.stream().map(r -> "its " + r).toList()))
                    .append(" in several variants").append(ref.variant() == null ? ""
                            : noneOfIt ? ", none of them " + ref.variant() : ", more than one of them " + ref.variant())
                    .append(": name one.\n").append(listing(ref, base, tables, asked.variants())).append('\n');
            if (untold.isEmpty()) b.append(namePull(named, keep, present, asked));
        }
        for (String r : untold) {
            List<RepoFile> files = unsettled.get(r).files();
            Set<String> precisions = tables.get(r).precisions(files);
            b.append(ref.repo()).append(" has ").append(files.size()).append(' ').append(r).append(" files")
                    .append(precisions.size() == 1 ? ", all " + precisions.iterator().next() : "")
                    .append(ref.variant() == null ? ", which no variant tells apart:" : ", and none is " + ref.variant() + " alone:");
            for (RepoFile f : files)
                b.append("\n  ").append(RepoIndex.CONTROL.matcher(f.path()).replaceAll("?"));
            b.append('\n');
        }
        if (!untold.isEmpty()) {
            if (!told.isEmpty() && !asked.keepToo().isEmpty()) b.append(asked.why());
            List<String> takeBase = new ArrayList<>(untold);
            if (!told.isEmpty()) takeBase.addAll(asked.keepToo());
            b.append(keepBase(told.isEmpty() ? ref : named.withVariant("<variant>"), keep, takeBase, present));
        }
        return b.append("Nothing was downloaded.").toString();
    }

    /**
     * The pull that names a variant, on a line of its own, with the roles {@code keep} keeps; where no one variant
     * settles every part that asks for one, it says so and takes the base's of the rest ({@link Asked#keepToo}); where
     * no file names a variant, the pull names none.
     */
    private static String namePull(FineTuneRef named, Collection<String> keep, Collection<String> present, Asked asked) {
        if (!asked.keepToo().isEmpty()) return asked.why() + keepBase(named.withVariant("<variant>"), keep, asked.keepToo(), present);
        return ARROW + "fornax pull " + named.withVariant(asked.variants().isEmpty() ? null : "<variant>")
                + (keep.isEmpty() ? "" : " --keep " + String.join(",", keep)) + "\n";
    }

    /**
     * The variants a refusal lists, and the parts whose base's are taken beside one: a variant named must settle every
     * part whose files are in several precisions ({@link PartFiles#asks}), so those listed are the precisions all of
     * them have; where they share none, those of the first ({@code first}), and the others' base's are taken
     * ({@code keepToo}). Another part's precision alone would leave the part that asks as unsettled as before.
     */
    private record Asked(Set<String> variants, String first, List<String> keepToo) {
        /** Why the base's of {@link #keepToo} are taken, where any are. */
        String why() {
            return "No one variant is its " + first + "'s and its " + String.join("'s and its ", keepToo) + "'s: name its "
                    + first + "'s.\n";
        }
    }

    /**
     * {@link Asked} for {@code tables}: of a part whose decision asks for a variant, the precisions of the files the
     * variant named left it; of one a variant named settled, those of all its files; a part no variant tells apart
     * ({@link PartFiles.Decision.Kind#UNTELLABLE}) is the base's anyway. Where no part asks, every precision the files have.
     */
    private static Asked asked(Map<String, PartFiles> tables, Map<String, PartFiles.Decision> unsettled) {
        Map<String, Set<String>> each = new LinkedHashMap<>();
        for (PartFiles t : tables.values()) {
            PartFiles.Decision d = unsettled.get(t.role());
            if (!t.asks(t.rows()) || d != null && d.kind() == PartFiles.Decision.Kind.UNTELLABLE) continue;
            each.put(t.role(), t.precisions(d != null ? d.files() : t.rows()));
        }
        if (each.isEmpty()) {
            Set<String> all = new LinkedHashSet<>();
            for (PartFiles t : tables.values()) all.addAll(t.precisions(t.rows()));
            return new Asked(all, null, List.of());
        }
        String first = each.keySet().iterator().next();
        Set<String> common = new LinkedHashSet<>(each.get(first));
        each.values().forEach(common::retainAll);
        if (!common.isEmpty()) return new Asked(common, first, List.of());
        return new Asked(each.get(first), first, each.keySet().stream().skip(1).toList());
    }

    /**
     * Each role, and where its part would come from: the repo's files for it, each with its variant and size, or the
     * base. What a refusal shows, so the variant to name can be picked from it.
     */
    private static String listing(FineTuneRef ref, ModelSet base, Map<String, PartFiles> tables, Set<String> variants) {
        StringBuilder b = new StringBuilder();
        int w = tables.keySet().stream().mapToInt(String::length).max().orElse(0);
        for (PartFiles t : tables.values()) {
            b.append("\n  ").append(String.format("%-" + w + "s", t.role())).append("  ");
            if (t.rows().isEmpty()) {
                b.append("from ").append(base.id()).append(" (the base): ").append(base.part(t.role()).orElseThrow().primary().fileName());
                continue;
            }
            b.append("from ").append(ref.repo()).append(':');
            for (RepoFile f : t.rows()) {
                String v = PartFiles.precision(f);
                b.append("\n  ").append(" ".repeat(w)).append("    ").append(v == null ? "(no variant in its name)" : v)
                        .append("  ").append(FornaxHub.bytes(Math.max(0, f.size()))).append("  ").append(RepoIndex.CONTROL.matcher(f.path()).replaceAll("?"));
            }
        }
        return "Its parts:" + b + (variants.isEmpty() ? "" : "\n  Variants: " + String.join(", ", variants));
    }
}
