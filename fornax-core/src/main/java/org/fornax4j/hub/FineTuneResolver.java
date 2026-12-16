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
 *   <li>Each role with several files is narrowed to the variant's; with no variant, or none of them the variant's, the
 *       refusal lists them all, with sizes, and for each role whether it comes from the repo or the base.</li>
 *   <li>Each part chosen is checked against the base's: its header, by a {@code Range} request, against the base's,
 *       read from disk when the base has it there, else from the Hub the same way.</li>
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
                if (refusal == null) refusal = new FineTunePlan.Refusal(FineTunePlan.Refusal.MISFIT, ref.repo() + " " + f.path()
                        + " fits none of " + base.id() + "'s " + String.join(", ", candidates) + ".\n"
                        + "Against its " + candidates.get(0) + ": " + fit.get(key(candidates.get(0), f)) + ".\n"
                        + keepBase(ref, keep, candidates) + "Nothing was downloaded.");
                for (String r : candidates) listed.get(r).add(f);
            }   // without the folders, it is no part, and is passed over
        }
        // each role's files before --keep empties its own: a choice's variant is the word that picks it out of these
        Map<String, List<RepoFile>> matched = new LinkedHashMap<>();
        byRole.forEach((r, files) -> matched.put(r, List.copyOf(files)));
        for (String k : keep) byRole.get(k).clear();

        if (refusal == null && byRole.values().stream().allMatch(List::isEmpty))
            refusal = new FineTunePlan.Refusal(FineTunePlan.Refusal.NO_PARTS, ref.repo() + " has no part of " + base.id()
                    + (keep.isEmpty() ? "" : " but those kept")
                    + ": none of its files is in a ComfyUI folder of " + base.id() + "'s parts ("
                    + String.join(", ", roles.stream().filter(r -> !ModelFolders.folders(r).isEmpty())
                    .map(r -> r + ": " + String.join("/, ", ModelFolders.folders(r)) + "/").toList())
                    + "), or fits one of them");

        if (refusal == null && ref.variant() != null
                && byRole.values().stream().flatMap(List::stream).noneMatch(f -> Variants.has(f.path(), ref.variant())))
            refusal = new FineTunePlan.Refusal(FineTunePlan.Refusal.NO_VARIANT, "No part of " + ref.repo() + " is "
                    + ref.variant() + ". " + listing(ref, base, byRole));
        Map<String, RepoFile> chosen = new LinkedHashMap<>();
        Map<String, List<RepoFile>> ambiguous = new LinkedHashMap<>();
        for (var e : byRole.entrySet()) {
            List<RepoFile> files = e.getValue();
            if (files.isEmpty()) continue;
            List<RepoFile> picked = ref.variant() == null ? files
                    : files.stream().filter(f -> Variants.has(f.path(), ref.variant())).toList();
            boolean noneOfIt = picked.isEmpty();
            if (noneOfIt) picked = files;   // none of the variant: the precisions the repo has of it
            // several of a part that the variant doesn't settle, such as a spatial and a temporal upscaler, both bf16:
            // the one whose header is the base part's, where only one is (#898); never one of several precisions where
            // no variant was named, or one none of them is: that asks for a variant of its own
            if (picked.size() > 1 && (ref.variant() != null && !noneOfIt || !Variants.narrows(picked)))
                picked = fitting(ref.repo(), commit, picked, base.part(e.getKey()).orElseThrow(), base.engine(), fit);
            if (picked.size() == 1) chosen.put(e.getKey(), picked.get(0));
            else ambiguous.put(e.getKey(), picked);
        }
        if (refusal == null && !ambiguous.isEmpty())
            refusal = new FineTunePlan.Refusal(FineTunePlan.Refusal.SEVERAL_VARIANTS, several(ref, named, base, keep, byRole, ambiguous));

        if (refusal == null)
            for (var e : chosen.entrySet()) {   // nothing is downloaded until every part is checked
                String why = check(ref.repo(), commit, e.getValue(), base.part(e.getKey()).orElseThrow(), base.engine(), fit);
                if (!why.isEmpty()) {
                    refusal = new FineTunePlan.Refusal(FineTunePlan.Refusal.MISFIT, misfit(ref, base, keep, e.getKey(), e.getValue(), why));
                    break;
                }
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
                        why == null || why.isEmpty() ? null : why, variant(f, matched.get(r))));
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

    /**
     * The variant that picks {@code f} out of its role's files, as {@link #plan} narrows them: its name's precision word,
     * where no other of them has it too; null for none, and for a file that isn't among them (it fits none of its roles).
     */
    private static String variant(RepoFile f, List<RepoFile> role) {
        if (!role.contains(f)) return null;
        String v = Variants.of(f.path()).orElse(null);
        if (v == null || role.stream().filter(g -> Variants.has(g.path(), v)).count() != 1) return null;
        return v;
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

    private static String misfit(FineTuneRef ref, ModelSet base, Collection<String> keep, String role, RepoFile f, String why) {
        return ref.repo() + " " + f.path() + " doesn't fit in place of " + base.id() + "'s " + role + ".\n"
                + "Its header: " + why + ".\n" + keepBase(ref, keep, List.of(role)) + "Nothing was downloaded.";
    }

    /**
     * The lines that say how to take the base's {@code roles} instead: the pull with {@code --keep}, on a line of its own,
     * keeping the roles {@code kept} already keeps as well, so that it is the whole command to run.
     */
    private static String keepBase(FineTuneRef ref, Collection<String> kept, Collection<String> roles) {
        Set<String> all = new LinkedHashSet<>(kept);
        all.addAll(roles);
        return "To take the base's " + String.join(" and ", roles) + " instead:\n"
                + ARROW + "fornax pull " + ref + " --keep " + String.join(",", all) + "\n";
    }

    /** What starts the line of a command to run, in a refusal. */
    static final String ARROW = "→ ";

    /** The most files of one part {@link #fitting} reads the headers of: a part is in a few files of one precision. */
    static final int MAX_FITTING = 8;

    /**
     * Of {@code files}, several of one part, those whose header fits the base's part: the one to take where only one
     * does; all of them, still several, where none or more than one does, or where there are more than
     * {@link #MAX_FITTING} (none is read then).
     */
    private List<RepoFile> fitting(String repo, String commit, List<RepoFile> files, Part own, String engine, Map<String, String> fit)
            throws IOException {
        if (files.size() > MAX_FITTING) return files;
        List<RepoFile> fits = new ArrayList<>();
        for (RepoFile f : files) if (check(repo, commit, f, own, engine, fit).isEmpty()) fits.add(f);
        return fits.size() == 1 ? fits : files;
    }

    /**
     * Why a plan can't choose: the parts a variant would narrow (files in several precisions, none or several of them
     * the variant named, if one is), with every part and the pull to name one; then each part a variant doesn't settle, with its files, and the
     * pull that takes the base's instead.
     */
    private static String several(FineTuneRef ref, FineTuneRef named, ModelSet base, Collection<String> keep,
                                  Map<String, List<RepoFile>> byRole, Map<String, List<RepoFile>> ambiguous) {
        StringBuilder b = new StringBuilder();
        Map<String, List<RepoFile>> untold = new LinkedHashMap<>(ambiguous);
        // a variant would narrow a part whose files are in several precisions: none of them the variant named, or
        // several (fp8 and fp8_scaled, named fp8)
        untold.values().removeIf(Variants::narrows);
        List<String> told = ambiguous.keySet().stream().filter(r -> !untold.containsKey(r)).toList();
        if (!told.isEmpty()) {
            boolean noneOfIt = ref.variant() == null || told.stream().flatMap(r -> ambiguous.get(r).stream())
                    .noneMatch(f -> Variants.has(f.path(), ref.variant()));
            b.append(ref.repo()).append(" has ").append(String.join(" and ", told.stream().map(r -> "its " + r).toList()))
                    .append(" in several variants").append(ref.variant() == null ? ""
                            : noneOfIt ? ", none of them " + ref.variant() : ", more than one of them " + ref.variant())
                    .append(": name one.\n").append(listing(ref, base, byRole)).append('\n');
            if (untold.isEmpty()) b.append(ARROW).append("fornax pull ").append(named.withVariant("<variant>"))
                    .append(keep.isEmpty() ? "" : " --keep " + String.join(",", keep)).append('\n');
        }
        for (var e : untold.entrySet()) {
            Set<String> precisions = new LinkedHashSet<>();
            for (RepoFile f : e.getValue()) precisions.add(PartFacts.named(f.path()).precision());
            b.append(ref.repo()).append(" has ").append(e.getValue().size()).append(' ').append(e.getKey()).append(" files")
                    .append(precisions.size() == 1 && precisions.iterator().next() != null
                            ? ", all " + precisions.iterator().next() : "")
                    .append(ref.variant() == null ? ", which no variant tells apart:" : ", and none is " + ref.variant() + " alone:");
            for (RepoFile f : e.getValue())
                b.append("\n  ").append(RepoIndex.CONTROL.matcher(f.path()).replaceAll("?"));
            b.append('\n');
        }
        if (!untold.isEmpty()) b.append(keepBase(told.isEmpty() ? ref : named.withVariant("<variant>"), keep, untold.keySet()));
        return b.append("Nothing was downloaded.").toString();
    }

    /**
     * Each role, and where its part would come from: the repo's files for it, each with its variant and size, or the
     * base. What a refusal shows, so the variant to name can be picked from it.
     */
    private static String listing(FineTuneRef ref, ModelSet base, Map<String, List<RepoFile>> byRole) {
        Set<String> variants = new LinkedHashSet<>();
        StringBuilder b = new StringBuilder();
        int w = byRole.keySet().stream().mapToInt(String::length).max().orElse(0);
        for (var e : byRole.entrySet()) {
            b.append("\n  ").append(String.format("%-" + w + "s", e.getKey())).append("  ");
            if (e.getValue().isEmpty()) {
                b.append("from ").append(base.id()).append(" (the base): ").append(base.part(e.getKey()).orElseThrow().primary().fileName());
                continue;
            }
            b.append("from ").append(ref.repo()).append(':');
            for (RepoFile f : e.getValue()) {
                String v = Variants.of(f.path()).orElse(null);
                if (v != null) variants.add(v);
                b.append("\n  ").append(" ".repeat(w)).append("    ").append(v == null ? "(no variant in its name)" : v)
                        .append("  ").append(FornaxHub.bytes(Math.max(0, f.size()))).append("  ").append(RepoIndex.CONTROL.matcher(f.path()).replaceAll("?"));
            }
        }
        return "Its parts:" + b + (variants.isEmpty() ? "" : "\n  Variants: " + String.join(", ", variants));
    }
}
