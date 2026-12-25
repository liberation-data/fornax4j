package org.fornax4j.cli;

import org.fornax4j.LocalModels;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.FineTuneOffer;
import org.fornax4j.hub.FineTuneRef;
import org.fornax4j.hub.PullPlan;
import org.fornax4j.hub.GgufFiles;
import org.fornax4j.hub.GgufHeader;
import org.fornax4j.cli.Args.UsageException;
import org.fornax4j.hub.RepoIndex;
import org.fornax4j.hub.RepoIndex.RepoFile;
import org.fornax4j.hub.RepoIndex.RepoInfo;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelKinds;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;
import org.fornax4j.hub.TextEncoders;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * {@code fornax pull}: an alias from {@link ModelCatalog}, or files picked from a repo, downloaded by {@link FornaxHub}
 * into the Hugging Face cache. A repo's files become an ad hoc {@link ModelSet}, one part per file.
 */
final class Pull {
    static final java.util.Set<String> OPTIONS = java.util.Set.of("revision", "kind", "with", "from", "variant", "keep", "as");
    /** {@code --yes}: a fine-tune's pull takes the recommended variant and downloads without asking (#931). */
    static final java.util.Set<String> FLAGS = java.util.Set.of("yes");

    static final String USAGE = """
            usage: fornax pull <alias> [--with GROUP] | <org/name>[@REV][:TAG] [file|glob...] [--revision REV] [--kind KIND]
                   fornax pull <set>+<org/name>[@REV][:VARIANT] [--keep ROLE,...] [--as NAME] [--yes]
                   fornax pull <set> --from <org/name> [--variant VARIANT] [--revision REV] [--keep ROLE,...] [--as NAME] [--yes]

              fornax pull qwen3-4b                                  an alias: every file it needs
              fornax pull flux3-klein --with pup                    and an optional part too (FLUX 3 Image Klein's
                                                                    prompt upsampler, for fornax image --upsample)
              fornax pull unsloth/Qwen3-4B-Instruct-2507-GGUF       list the repo's GGUF models (and ask)
              fornax pull unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M
              fornax pull Qwen/Qwen3-0.6B-GGUF Qwen3-0.6B-Q8_0.gguf README.md
              fornax pull some/repo '*.json'                        globs match paths in the repo
              fornax pull some/fine-tune                            a fine-tune whose card names a set's model:
                                                                    pulled as a fine-tune of that set
              fornax pull ltx-2.5-distilled+some/fine-tune:q8_0     a fine-tune of a set: its parts from the repo,
                                                                    the rest from the set
              fornax pull ltx-2.5-distilled --from some/fine-tune --variant q8_0 --keep llm
                                                                    the same, keeping the set's own text encoder
              fornax pull some/fine-tune --as fox                   named fox, to run as fornax video fox ...

            Files go to the shared server's Hugging Face cache, so it serves what you pull: the model-cache a
            shared-server.properties names, else ~/.cache/huggingface/hub, the one `hf download` uses by default, so
            each sees the other's files. It says which, and warns when HF_HUB_CACHE, HF_HOME, HF_TOKEN or FORNAX_HOME
            say otherwise: they don't move it. Files already there (or in the shared server's model-dirs) are used as
            they are; an interrupted download resumes. Gated repos need their terms accepted on huggingface.co and
            the token in the cache's folder (HF_HOME=<that folder> hf auth login).

            What a repo's model is for is told from its files: the catalogue set that uses the file, else the
            GGUF's header, else the repo's config. It is never needed, but --kind KIND (one of %s)
            overrides it for this pull's Try it line, for a repo that is told wrongly.

            A fine-tune of a multi-part image or video set (LTX-2.5, FLUX, Qwen-Image, ...) is pulled as a set of its
            own: each of the set's parts the repo has (in ComfyUI's folders, split/diffusion_models/, text_encoders/,
            vae/, latent_upscale_models/, at any depth, or told by their headers), the set's own for the rest and for
            each role --keep names. A repo whose card's base_model is a set's model is pulled so by its name alone.
            Where the repo has its diffusion model in several precisions, VARIANT picks one (q8_0, q4_k_m, fp8, int8,
            bf16...); without it, the pull lists them, each with its size and whether the whole set fits this
            machine's memory (✓, ⚠ little room, ✗ won't run here), and at a terminal asks which, Enter taking the
            largest that fits; elsewhere, or with --yes, it takes that one and says so. Before downloading it shows the
            plan (each part, its precision and size, the fine-tune's or the set's) and, at a terminal, asks to go on
            (--yes doesn't). Each part's header is checked
            against the set's before anything is downloaded, and one of another shape is refused by name. The pull
            pins the repo's commit and each file's sha256 and keeps the set, so the reference names it in every
            command, and in fornax server -m, from then on, offline too; fornax list shows it, fornax rm removes it.
            It also gets a short name to type in place of the reference: --as NAME (lower-case letters, digits, '.',
            '_', '-'), else the one it had, else the repo's name (some/fine-tune is fine-tune), made unique with its
            variant or a number where another set has it. The name works wherever the reference does, until
            fornax rm NAME removes the set.""".formatted(kindNames());

    private final FornaxHub hub;
    private final RepoIndex index;
    private final PrintStream out, err;
    private final BufferedReader in;
    private final boolean interactive;
    /** Where the cache came from ({@link CliCache#why}), said once a pull starts; null unsaid. */
    private final String cacheWhy;

    Pull(FornaxHub hub, RepoIndex index, PrintStream out, PrintStream err, BufferedReader in, boolean interactive) {
        this(hub, null, index, out, err, in, interactive);
    }

    Pull(FornaxHub hub, String cacheWhy, RepoIndex index, PrintStream out, PrintStream err, BufferedReader in,
            boolean interactive) {
        this.cacheWhy = cacheWhy;
        this.hub = hub;
        this.index = index;
        this.out = out;
        this.err = err;
        this.in = in;
        this.interactive = interactive;
    }

    int run(Args a) throws IOException {
        String target = a.positional(0);
        if (target == null) throw new UsageException("which model? Give an alias or a Hugging Face repo");
        Optional<FineTuneRef> fineTune = fineTune(a, target);
        if (fineTune.isPresent()) return pullFineTune(a, fineTune.get());
        if (a.options().containsKey("from"))
            throw new UsageException("--from is for a fine-tune of a set: fornax pull <set> --from <org/name>");
        String fineTuneOption = a.options().containsKey("variant") ? "variant" : a.options().containsKey("keep") ? "keep"
                : a.options().containsKey("as") ? "as" : null;
        if (fineTuneOption != null && ModelCatalog.byName(target).isPresent())
            throw new UsageException("--" + fineTuneOption + " is for a fine-tune of a set: fornax pull <set> --from <org/name>");
        String revision = a.option("revision", "main");
        Kind kind = kind(a.option("kind", null));
        var alias = ModelCatalog.byName(target);
        if (alias.isPresent()) {
            if (!a.rest(1).isEmpty()) throw new UsageException(target + " is an alias; it names its own files");
            if (kind != null) throw new UsageException(target + " is an alias; it is " + alias.get().kind().aNoun());
            if (a.options().containsKey("revision")) throw new UsageException(target + " is an alias; it pins its own revisions");
            ModelSet m = with(alias.get(), a.option("with", null));
            out.println(m.id() + ": " + m.title() + " (" + m.engine() + ")");
            notes(m, out);
            groups(alias.get(), m, out);
            pull(m);
            String hint = tryIt(m);
            if (hint != null) out.println(hint);
            if (alias.get().optionalGroup(ModelCatalog.UPSAMPLER).isPresent() && m.optionalGroup(ModelCatalog.UPSAMPLER).isEmpty())
                out.println(upsampleHint(m));
            return 0;
        }
        if (a.options().containsKey("with")) throw new UsageException("--with names an optional part of an alias ("
                + String.join(", ", ModelCatalog.all().stream().filter(m -> !m.optional().isEmpty()).map(ModelSet::id).toList())
                + "), not of a repo");
        ModelRef ref = ModelRef.tryParse(target).orElseThrow(() -> new UsageException(ModelRef.urlHint(target)
                .map(r -> "a URL isn't a model reference: " + (Fmt.plain(r.replace(':', '/')) ? "use fornax pull " + r : "give org/name[@REV][:TAG]"))
                .orElse("not an alias or an org/name repo: " + target + "\n  aliases: " + Models.aliases())));
        if (ref.revision() != null && a.options().containsKey("revision"))
            throw new UsageException("give the revision once: " + ref.repo() + "@REV or --revision REV");
        if (ref.revision() != null) revision = ref.revision();
        String repo = ref.repo(), tag = ref.tag();
        List<String> patterns = a.rest(1);
        if (tag != null && !patterns.isEmpty()) throw new UsageException("give either " + repo + ":TAG or file names, not both");
        RepoInfo info = index.info(repo, revision);
        // a fine-tune whose card names a catalogue set's model: pulled as a fine-tune of that set (#931)
        Optional<FineTuneRef> asFineTune = patterns.isEmpty() && kind == null ? fineTuneOf(info, ref, a) : Optional.empty();
        if (asFineTune.isPresent()) return pullFineTune(a, asFineTune.get());
        if (fineTuneOption != null)
            throw new UsageException("--" + fineTuneOption + " is for a fine-tune of a set, and " + repo + " isn't one: fornax pull <set> --from <org/name>");
        // a tag that matches several of a set's parts is refused as one, saying what runs them (#898)
        try { hub.refuseSetParts(info, revision, new ModelRef(repo, null, tag).setPartsMatched(info.files().stream().map(RepoFile::path).toList())); }
        catch (IllegalArgumentException e) { throw new Main.Failure(e.getMessage()); }
        List<RepoFile> files = select(info, tag, patterns);
        if (files.isEmpty()) {
            files = choose(info, revision);
            if (files.isEmpty()) return 0;
        }
        try { hub.refuseSetParts(info, revision, files.stream().map(RepoFile::path).toList()); }   // before any download (#889, #898)
        catch (IllegalArgumentException e) { throw new Main.Failure(e.getMessage()); }
        Map<String, Path> pulled = pull(adHoc(target, repo, revision, files, kind));
        out.println(repo + " @ " + Fmt.name(info.commit().substring(0, Math.min(12, info.commit().length()))) + " in " + hub.cacheRoot());
        var models = GgufFiles.models(files.stream().map(RepoFile::path).toList());
        if (models.size() == 1) {
            String file = models.keySet().iterator().next();
            Path gguf = pulled.get(models.get(file).get(0));
            // the card beside it, for what it says that the header can't (a text encoder's, #758): a pull downloading
            // the GGUF has pulled it already; this pulls it for one downloaded before
            if (gguf != null) hub.pullCard(repo, gguf);
            String hint = tryIt(repo, file, gguf, kind);
            if (hint != null) out.println(hint);
        }
        return 0;
    }

    /**
     * The fine-tune the arguments name, if they name one: {@code <set>+<org/name>[@REV][:VARIANT]}, or a set with
     * {@code --from <org/name>}, {@code --variant} and {@code --revision} (the one string's parts, given apart), or the
     * short name of one a pull has kept.
     *
     * @throws UsageException for {@code --from} after a name that isn't a catalogue set, or a part given twice
     */
    static Optional<FineTuneRef> fineTune(Args a, String target) {
        String from = a.option("from", null), variant = a.option("variant", null), revision = a.option("revision", null);
        if (from != null) {
            if (FineTuneRef.looksLike(target)) throw new UsageException("give the repo once: " + target + " names it, so drop --from");
            var base = ModelCatalog.byName(target).filter(m -> m.fineTune() == null).orElseThrow(() -> new UsageException(
                    "--from names a fine-tune of a set, and " + target + " isn't one: give a set's alias, such as ltx-2.5-distilled"));
            ModelRef repo = ModelRef.tryParse(from).filter(r -> r.tag() == null)
                    .orElseThrow(() -> new UsageException("--from takes a repo, org/name[@REV]: " + from));
            if (repo.revision() != null && revision != null) throw new UsageException("give the revision once: " + from + " or --revision");
            try { return Optional.of(new FineTuneRef(base.id(), repo.repo(), repo.revision() != null ? repo.revision() : revision, variant)); }
            catch (IllegalArgumentException e) { throw new UsageException(e.getMessage()); }
        }
        // a kept fine-tune by its short name (#931) is pulled as its reference would be, not as a catalogue alias
        Optional<FineTuneRef> ref = FineTuneRef.tryParse(target)
                .or(() -> ModelCatalog.byName(target).map(ModelSet::fineTune).map(ModelSet.FineTune::reference));
        if (ref.isEmpty()) return ref;
        if (variant != null && ref.get().variant() != null) throw new UsageException("give the variant once: " + target + " or --variant");
        if (revision != null && ref.get().revision() != null) throw new UsageException("give the revision once: " + target + " or --revision");
        FineTuneRef r = ref.get();
        return Optional.of(new FineTuneRef(r.base(), r.repo(), r.revision() != null ? r.revision() : revision,
                r.variant() != null ? r.variant() : variant));
    }

    /**
     * The fine-tune a repo is, pulled by its name alone ({@code fornax pull org/repo}): where its files are a ComfyUI
     * set's parts and its card's {@code base_model} is a catalogue set's model, a fine-tune of that set (the first of
     * them, the others said), its tag the variant; empty for any other repo, which is pulled as it was before.
     */
    private Optional<FineTuneRef> fineTuneOf(RepoInfo info, ModelRef ref, Args a) {
        String tag = ref.tag();
        if (tag != null && (tag.contains(".") || tag.contains("/"))) return Optional.empty();   // a file, not a variant
        String variant = a.option("variant", null);
        String revision = ref.revision() != null ? ref.revision() : a.option("revision", null);
        Optional<FineTuneRef> ft = hub.fineTuneOf(info, revision, variant != null ? variant : tag);
        if (ft.isEmpty()) return ft;
        if (variant != null && tag != null) throw new UsageException("give the variant once: " + ref + " or --variant");
        List<ModelSet> others = hub.fineTuneBases(info).stream().filter(b -> !b.id().equals(ft.get().base())).toList();
        out.println(Fmt.name(info.repo()) + " is a fine-tune of " + ft.get().base() + "'s model: pulled as a set beside it"
                + (others.isEmpty() ? "" : " (for " + String.join(" or ", others.stream()
                        .map(b -> "fornax pull " + ft.get().withBase(b.id())).toList()) + ")"));
        return ft;
    }

    /**
     * A fine-tune's pull: the set assembled from its repo and checked ({@link FornaxHub#fineTune}, nothing downloaded
     * until every part fits), each role and where it comes from, then the download, which keeps the set pinned. Offline,
     * a fine-tune kept before is pulled as it was kept (its files are all there, or the pull says which aren't).
     */
    private int pullFineTune(Args a, FineTuneRef ref) throws IOException {
        if (!a.rest(1).isEmpty()) throw new UsageException(ref + " is a fine-tune of a set; it names its own files");
        if (a.options().containsKey("kind")) throw new UsageException(ref + " is a fine-tune of a set, of its kind");
        if (a.options().containsKey("with")) throw new UsageException("--with names an optional part of a set, not of a fine-tune");
        List<String> keep = a.option("keep", null) == null ? List.of() : java.util.Arrays.stream(a.option("keep", null).split(","))
                .map(String::strip).filter(k -> !k.isEmpty()).toList();
        // misused as --with's group is: a usage error naming what it takes, before any request
        if (a.option("keep", null) != null && keep.isEmpty()) throw new UsageException("--keep needs a role: one of the set's parts");
        var named = ModelCatalog.byName(ref.base()).filter(b -> b.fineTune() == null);
        if (named.isPresent()) {
            List<String> roles = named.get().parts().stream().map(Part::role).toList();
            for (String k : keep)
                if (!roles.contains(k)) throw new UsageException(named.get().id() + " has no part " + k + " to keep; its parts are "
                        + String.join(", ", roles));
        }
        boolean ask = interactive && !a.has("yes");
        out.println(Main.style.fire(Fmt.name(ref.repo())));
        ModelSet m;
        PullPlan plan = null;
        FineTuneOffer offer = null;
        try {
            long working = working(ref);
            offer = hub.offerFineTune(ref, keep, b -> fit.apply(b + working));
            if (offer.options().isEmpty()) throw new Main.Failure(offer.plan().refusal().message());
            FineTuneOffer.Option o = offer.asks() ? choose(offer, ask) : offer.options().get(0);
            if (o == null) return 0;
            if (o.plan().refusal() != null) throw new Main.Failure(o.plan().refusal().message());
            m = o.plan().set();
            plan = o.pull();
            if (!offer.asks() && o.mark() != FineTuneOffer.Mark.FITS && o.why() != null)
                out.println(Main.style.warning(o.variant() == null ? m.id() + ": " + o.why() : o.variant() + ": " + o.why()));
        } catch (HubException e) {
            var kept = hub.named(ref.toString());
            if (e.reason() != HubException.Reason.OFFLINE || kept.isEmpty() || !java.util.Set.copyOf(kept.get().fineTune().kept()).equals(java.util.Set.copyOf(keep))) throw e;   // --keep in any order
            m = kept.get();
        }
        String as = a.option("as", null);
        if (as != null) {   // checked before anything is downloaded
            String why = hub.fineTuneNameRefusal(as, m.fineTune().reference());
            if (why != null) throw new UsageException(why);
        }
        out.println(m.id() + ": " + m.title() + " (" + m.engine() + ")");
        planTable(m, plan);
        if (offer == null) notes(m, out);   // a set kept before, offline: its licence as it was saved
        else {
            // information, not a question: once, before the download is asked, and as it is under --yes
            for (String note : offer.notes()) out.println(Main.style.warning(note));
            gated(m, out);
        }
        if (plan != null && !plan.complete() && ask) {
            out.print("Download " + Fmt.bytes(plan.bytesToDownload()) + "? [Y/n] ");
            out.flush();
            String yes = in.readLine();
            if (yes == null || !(yes.isBlank() || yes.strip().equalsIgnoreCase("y") || yes.strip().equalsIgnoreCase("yes"))) {
                out.println("Nothing was downloaded.");
                return 0;
            }
        }
        pull(m);
        out.println(m.fineTune().repo() + " @ " + m.fineTune().commit().substring(0, 12) + ", kept in " + hub.setsFolder());
        // a short name to run it by (#931); the reference keeps naming it too
        String name;
        try { name = hub.nameFineTune(m, as); }
        catch (IllegalArgumentException e) { throw new UsageException(e.getMessage()); }   // taken since it was checked
        catch (IOException e) {   // kept, but a name couldn't be written (a home that can't be written): the reference names it
            out.println(Main.style.warning(m.id() + " couldn't be given a short name (" + Main.describe(e, hub) + "): run it by its reference"));
            name = m.id();
        }
        out.println(Main.style.fire("ready as \"" + name + "\""));
        command(m, name).ifPresent(h -> out.println(Main.style.next(h.command()) + h.then()));
        return 0;
    }

    /**
     * Whether a fine-tune's set of so many bytes, its working memory included, fits this machine now: a test's own
     * answer in place of this machine's.
     */
    java.util.function.LongFunction<org.fornax4j.MemoryCheck.Fit> fit = b -> org.fornax4j.MemoryCheck.fit(org.fornax4j.sd.FineTuneMemory.LIBRARY, b);

    /** The working memory a fine-tune's set needs beside its files, where it is measured: a video model's. */
    long working(FineTuneRef ref) {
        return hub.fineTuneBaseOf(ref).map(b -> org.fornax4j.sd.FineTuneMemory.working(b.kind())).orElse(0L);
    }

    /**
     * The variant to pull, of an offer with several: listed with what each set takes and whether it fits, the
     * recommended one marked. At a terminal ({@code ask}) Enter takes the recommended one, or a variant's name another;
     * else the recommended one is taken, and said. Null for nothing to pull.
     *
     * @throws Main.Failure where none can be run here and none is named, or the one named can't be loaded
     */
    private FineTuneOffer.Option choose(FineTuneOffer offer, boolean ask) throws IOException {
        var rec = offer.recommended();
        String role = offer.role();
        out.println("Which precision? (the " + role.replace('_', ' ') + "; the rest follows)");
        int vw = offer.options().stream().mapToInt(o -> o.variant().length()).max().orElse(0);
        java.util.List<String> sizes = offer.options().stream().map(o -> o.partBytes(role) == null ? "?" : Fmt.bytes(o.partBytes(role))).toList();
        int sw = sizes.stream().mapToInt(String::length).max().orElse(0);
        for (int i = 0; i < offer.options().size(); i++) {
            var o = offer.options().get(i);
            String mark = switch (o.mark()) {
                case FITS -> Main.style.fitsMark();
                case LITTLE_ROOM -> Main.style.tightMark();
                case NO -> Main.style.noMark();
            };
            String note = rec.filter(r -> r == o).isPresent()
                    ? o.fit() == org.fornax4j.MemoryCheck.Fit.UNKNOWN ? "the largest; free memory isn't known here" : "best quality that fits"
                    : o.fit() == org.fornax4j.MemoryCheck.Fit.UNKNOWN && o.plan().refusal() == null ? null : o.why();
            String cached = o.downloaded() ? "already downloaded" : null;
            String words = java.util.stream.Stream.of(note, cached).filter(java.util.Objects::nonNull)
                    .collect(java.util.stream.Collectors.joining(", "));
            // padded before it is dimmed: the colour codes would count as width
            out.println("  " + mark + " " + String.format(Locale.ROOT, "%-" + vw + "s  ", o.variant())
                    + Main.style.dim(String.format(Locale.ROOT, "%" + sw + "s", sizes.get(i)))
                    + (words.isEmpty() ? "" : "  " + words) + (rec.filter(r -> r == o).isPresent() ? "   ← recommended" : ""));
            // a part of its own that doesn't load: the base's is offered, never taken unasked (#898)
            if (o.keepInstead() != null)
                out.println("      " + Main.style.arrow() + " use the base's " + o.keptInsteadWords()
                        + " instead: " + Main.style.command(o.keepInstead()));
        }
        if (offer.options().stream().anyMatch(o -> o.keepInstead() != null))
            out.println("  With the base's part, " + org.fornax4j.hub.FineTunes.MAY_DIFFER + ".");
        // none can be pulled, by any name: why, as the plan of the first says, not an offer to name one
        if (offer.options().stream().allMatch(o -> o.plan().refusal() != null))
            throw new Main.Failure(offer.options().get(0).plan().refusal().message());
        if (!ask) {
            var o = rec.orElseThrow(() -> new Main.Failure("None of " + offer.plan().ref().repo() + "'s variants can be run here; "
                    + "name one to pull it anyway: " + offer.plan().ref().withVariant("<variant>")));
            out.println("Taking " + o.variant() + (o.fit() == org.fornax4j.MemoryCheck.Fit.UNKNOWN ? ", the largest" : ", the largest that fits")
                    + "; name another with :VARIANT or --variant.");
            return o;
        }
        out.print(rec.map(r -> "Enter for " + r.variant() + ", or type one: ").orElse("None fits here. Type one to pull it anyway, or Enter to cancel: "));
        out.flush();
        String line = in.readLine();
        if (line == null) { out.println(); out.println("Nothing was downloaded."); return null; }   // end of input: as no
        String v = line.strip();
        if (v.isEmpty()) {
            if (rec.isEmpty()) { out.println("Nothing was downloaded."); return null; }
            return rec.get();
        }
        var o = offer.option(v).orElseThrow(() -> new UsageException("not one of the variants: " + v));
        if (o.plan().refusal() != null) throw new Main.Failure(o.plan().refusal().message());
        return o;
    }

    /**
     * Each of a fine-tune's parts: its precision, its size, whether the fine-tune's or the base's, and whether it is
     * downloaded already; {@code plan} null (offline, a set kept before) leaves out the sizes.
     */
    private void planTable(ModelSet m, PullPlan plan) throws IOException {
        ModelSet base = ModelCatalog.base(m);
        int w = m.parts().stream().mapToInt(p -> p.role().length()).max().orElse(0);
        out.println("Plan");
        for (Part p : m.parts()) {
            boolean own = base.part(p.role()).map(bp -> bp.equals(p)).orElse(false);
            var item = plan == null ? null : plan.items().stream().filter(i -> i.part().role().equals(p.role())).findFirst().orElse(null);
            String precision = own ? "" : java.util.Objects.requireNonNullElse(org.fornax4j.hub.PartFacts.named(p.primary().file()).precision(), "")
                    .toLowerCase(Locale.ROOT);
            String size = item == null ? "" : item.present() == null && item.size() < 0 ? "?" : Fmt.bytes(item.bytes());   // ? where the Hub gave none
            String from = own ? "base" + (m.fineTune().kept().contains(p.role()) ? " (kept)" : "") : "fine-tune";
            String done = item != null && !item.needed() ? Main.style.done("already downloaded") : "";
            out.println(String.format(Locale.ROOT, "  %-" + w + "s  %-10s %9s  %-12s %s", p.role(), precision, size, from, done).stripTrailing());
        }
    }

    /**
     * The set with the optional groups {@code --with} names (comma-separated) among its parts, so the pull plans,
     * checks the disk for and downloads them with the set; the set as it is without {@code --with}. A set's optional
     * groups are never pulled unasked: one may be larger than the set (#773).
     *
     * @throws UsageException for a group the set hasn't, naming those it has
     */
    static ModelSet with(ModelSet m, String groups) {
        if (groups == null) return m;
        List<String> names = java.util.Arrays.stream(groups.split(",")).map(String::strip).filter(g -> !g.isEmpty()).toList();
        if (names.isEmpty()) throw new UsageException("--with needs a name: " + (m.optional().isEmpty() ? m.id() + " has no optional parts" : m.groupNames()));
        try { return m.including(names); }
        catch (IllegalArgumentException e) { throw new UsageException(e.getMessage()); }
    }

    /**
     * The set's optional groups: each one {@code --with} took, with its license (which may differ from the set's), and
     * each one it didn't, with how to pull it; {@code pulled} is the set as {@link #with} gave it.
     */
    static void groups(ModelSet set, ModelSet pulled, PrintStream out) {
        for (ModelSet.OptionalGroup g : set.optional()) {
            if (pulled.optionalGroup(g.name()).isEmpty()) out.println("  With " + g.name() + ": " + g.title() + " (" + g.engine() + ")"
                    + (g.license() == null ? "" : "; License: " + g.license()));
            else out.println("  Optional, not pulled: " + g.name() + ", " + g.title() + " (fornax pull " + set.id() + " --with "
                    + g.name() + ")");
        }
    }

    /** The command that draws with a set's prompt upsampler, once it is pulled. */
    static String upsampleHint(ModelSet m) {
        return new Hint(List.of("image", m.id(), "a brick kiln at dusk", "--upsample"), "").line()
                + "   (the upsampler rewrites the prompt first)";
    }

    /** The kinds {@code --kind} takes, by name: {@code chat}, {@code vision}, {@code embedding}, ... */
    static String kindNames() {
        return String.join(", ", java.util.Arrays.stream(Kind.values()).map(k -> k.name().toLowerCase(Locale.ROOT)).toList());
    }

    /**
     * The kind {@code --kind} names, in any case, or null when it isn't given.
     *
     * @throws UsageException for a name that is no {@link Kind}
     */
    static Kind kind(String name) {
        if (name == null) return null;
        try { return Kind.valueOf(name.strip().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw new UsageException("--kind " + name + " isn't a kind: give one of " + kindNames()); }
    }

    private Map<String, Path> pull(ModelSet set) throws IOException {
        // which cache, once a pull has got as far as using it (a mistake in the arguments says only the mistake)
        if (cacheWhy != null) err.println("[fornax] cache: " + hub.cacheRoot() + " (" + cacheWhy + ")");
        return hub.pull(set, new PullLine(err, interactive));
    }

    /**
     * What to know before pulling a set: its license, where it limits use, and whether its repo is gated (a fine-tune's
     * base's, for the parts it takes from it).
     */
    static void notes(ModelSet m, PrintStream out) {
        if (m.license() != null) out.println("  License: " + m.license());
        gated(m, out);
    }

    /** For a gated set, what to do before its pull. */
    static void gated(ModelSet m, PrintStream out) {
        if (m.gated()) out.println("  Gated: accept the terms on huggingface.co/" + ModelCatalog.base(m).parts().get(0).primary().repo()
                + " and put a token in the cache's token file (fornax info names it) first.");
    }

    /**
     * The command that runs a set, as the arguments after {@code fornax}, and what to do once it runs (", then POST
     * /v1/embeddings"; empty for nothing): a command the CLI takes for that set, as {@code CommandsTest} checks.
     * Placeholder files are named for what they are: {@code picture.png}, {@code page.png}, {@code speech.wav}.
     */
    record Hint(List<String> argv, String then) {
        /** The line printed after a pull: "Try it: fornax chat qwen3-4b", an argument with a space in quotes. */
        String line() { return "Try it: " + Main.style.command(command()) + then; }

        /** The command alone, as typed: "fornax chat qwen3-4b", an argument with a space in quotes. */
        String command() {
            var words = argv.stream().map(x -> x.matches("[-\\w.,/:@+=]+") ? x : "\"" + x + "\"").toList();
            return "fornax " + String.join(" ", words);
        }
    }

    /**
     * The command that runs a catalogue set, by its kind: empty where no {@code fornax} command runs it (a detector or
     * a segmentation model, which only Java code loads), and for a voice activity detector other than the one
     * {@code transcribe --vad} takes.
     */
    static Optional<Hint> command(ModelSet m) { return command(m, m.id()); }

    /** {@link #command(ModelSet)} with the set named {@code id}: a fine-tune by the short name its pull gave it. */
    static Optional<Hint> command(ModelSet m, String id) {
        return Optional.ofNullable(switch (m.kind()) {
            case CHAT -> new Hint(List.of("chat", id), "");
            case VISION -> new Hint(List.of("see", id, See.isOcria(id) ? "page.png" : "picture.png"), "");
            case EMBEDDING -> server(id, "/v1/embeddings");
            case RERANK -> server(id, "/v1/rerank");
            case SPEECH -> new Hint(List.of("speak", "--model", id, "Hello from Fornax"), "");
            case TRANSCRIPTION -> new Hint(List.of("transcribe", "--model", id, "speech.wav"), "");
            case IMAGE -> new Hint(Image.needsRef(m) ? List.of("image", id, "--ref", "picture.png", "make it night")
                    : List.of("image", id, "a brick kiln at dusk"), "");
            case SONG -> new Hint(List.of("song", id, "acoustic folk, warm male vocal"), "");
            case VIDEO -> new Hint(List.of("video", id, "a fox in the snow at dusk"), "");
            case DETECTION -> server(id, "/v1/detections");
            case SEGMENTATION -> null;
            case VAD -> id.equals(Transcribe.VAD) ? new Hint(List.of("transcribe", "--vad", "speech.wav"), "") : null;
        });
    }

    /** A model the server runs and no other command does, loaded at start and asked at {@code endpoint}. */
    private static Hint server(String model, String endpoint) {
        return new Hint(List.of("server", "-m", model), ", then POST " + endpoint);
    }

    /** What to try once a catalogue set is pulled: {@link #command}'s line, or what does run it; null for nothing. */
    static String tryIt(ModelSet m) {
        return command(m).map(Hint::line).orElse(switch (m.kind()) {
            case SEGMENTATION -> "Load it from Java with fornax-onnx (VisionWeights); the fornax command doesn't run it yet.";
            default -> null;
        });
    }

    /**
     * What to try once one GGUF is pulled from a repo, {@code gguf} on disk (or null), as {@link ModelKinds} tells what
     * it is: the hint of a catalogue set that uses the file ({@link ModelKinds#set}); else, for the file by reference
     * ({@code repo:file}), what its header says it is for, as the server decides it ({@link LocalModels#use(String, Map)}):
     * chat for a language model llama.cpp's chat path loads, or the server's endpoint for an embedding, reranking or
     * stem-separation model, then, by what the files say, the server's route for it ({@link #served}), as a server
     * lists it by that reference once it is in the cache (#747). A file that is no model to run by reference ({@link LocalModels#noUse}: an encoder, an
     * image, video or speech model's weights, or one whose header doesn't say) gets a line that says what it is, and so
     * does a file whose header can't be read: Fornax4j says it can't tell rather than call it a chat model (#707). A
     * language model whose model card, pulled beside it, says it is a text encoder for an image model
     * ({@link TextEncoders#imageSets}) gets {@link #textEncoder}'s lines instead of chat's. Null when no command fits,
     * or the file's name isn't one to put in a command ({@link Fmt#plain}).
     *
     * @param kind the kind {@code --kind} gave, which overrides what the files say; null for none
     */
    static String tryIt(String repo, String file, Path gguf, Kind kind) {
        var set = ModelKinds.set(repo, file);
        if (kind == null && set.isPresent()) return tryIt(set.get());
        var helper = ModelCatalog.withOptionalFile(repo, file);   // an optional group's file: its set runs it
        if (kind == null && helper.isPresent()) {
            ModelSet m = helper.get();
            var g = m.optional().stream().filter(o -> o.parts().stream().anyMatch(p -> p.uses(repo, file))).findFirst().orElseThrow();
            return repo + ":" + file + " is " + m.id() + "'s " + g.name() + " (" + g.title() + "): fornax pull " + m.id()
                    + " --with " + g.name() + " pulls all of it" + (g.name().equals(ModelCatalog.UPSAMPLER)
                    ? ", for fornax image " + m.id() + " \"...\" --upsample" : "") + ".";
        }
        String ref = repo + ":" + file;
        if (!Fmt.plain(file)) return null;
        Capability use;
        if (kind != null) use = kind == Kind.VISION ? Capability.CHAT : LocalModels.USES.stream()
                .filter(u -> ModelKinds.kind(u).orElse(null) == kind).findFirst().orElse(null);
        else {
            Map<String, Object> header = gguf == null ? Map.of() : ModelKinds.beside(GgufHeader.read(gguf), gguf);
            if (header.isEmpty()) return "Fornax4j can't tell what " + ref + " is for: its GGUF header can't be read; --kind KIND says what it is for.";
            var forImages = TextEncoders.imageSets(gguf, header);
            if (forImages.isPresent()) return textEncoder(ref, forImages.get());
            var none = LocalModels.noUse(header);
            if (none.isPresent()) return "No command runs " + ref + " on its own: it is " + none.get() + ".";
            use = LocalModels.use(ref, header);
        }
        Hint hint = use == null ? null : switch (use) {
            case CHAT -> new Hint(List.of("chat", ref), "");
            case EMBEDDING -> server(ref, "/v1/embeddings");
            case RERANK -> server(ref, "/v1/rerank");
            case STEMS -> server(ref, "/v1/audio/stems");
            default -> null;
        };
        if (hint == null) return null;
        // what the files say is what a server reads too, so it lists the model by this reference; --kind it doesn't read
        return kind == null ? hint.line() + System.lineSeparator() + served(ref, use) : hint.line();
    }

    /**
     * The line after a reference's "Try it" that names the server's route for it: a Fornax4j Server using this cache
     * lists the model in {@code GET /v1/models} and serves it, running already or not, with no {@code -m} (#747).
     */
    static String served(String ref, Capability use) {
        String route = switch (use) {
            case CHAT -> "/v1/chat/completions";
            case EMBEDDING -> "/v1/embeddings";
            case RERANK -> "/v1/rerank";
            default -> "/v1/audio/stems";
        };
        return "A Fornax4j Server lists it in GET /v1/models, without -m or a restart: POST " + route
                + " with \"model\": \"" + ref + "\"";
    }

    /**
     * What a text encoder for image models is ({@code sets}: the image sets it fits, as {@link TextEncoders#imageSets}
     * names them, best first), as its model card says, and the command that draws with it in place of the first set's
     * own: {@code fornax image <set> "..." --text-encoder <ref>}. One that fits no set here says so, and no command: it
     * can't stand in for any encoder Fornax4j has.
     */
    static String textEncoder(String ref, List<ModelSet> sets) {
        if (sets.isEmpty()) return ref + " is a text encoder (no matching image model here), as its model card says: no image "
                + "model Fornax4j has takes a text encoder of its shape.";
        List<String> ids = sets.stream().map(ModelSet::id).toList();
        String names = ids.size() == 1 ? ids.get(0)
                : String.join(", ", ids.subList(0, ids.size() - 1)) + " and " + ids.get(ids.size() - 1);
        var argv = new ArrayList<>(command(sets.get(0)).orElseThrow().argv());
        argv.addAll(List.of("--text-encoder", ref));
        return ref + " is a text encoder for " + names + ", as its model card says." + System.lineSeparator()
                + new Hint(argv, "").line();
    }

    /** {@link #tryIt(String, String, Path, Kind)} by what the files say, with no {@code --kind}. */
    static String tryIt(String repo, String file, Path gguf) { return tryIt(repo, file, gguf, null); }

    /**
     * Files picked from a repo, as a set FornaxHub can pull: one part per file, its role the file's path. Its kind is
     * {@code kind} ({@code --kind}) when given, else {@link ModelKinds#kind}'s for its model (its first GGUF, else its
     * first file) from what of it is on disk already: null where that can't be told yet, never a guessed chat (#707).
     */
    ModelSet adHoc(String name, String repo, String revision, List<RepoFile> files, Kind kind) {
        List<Part> parts = files.stream().map(f -> new Part(f.path(), List.of(new Source(repo, f.path(), revision)))).toList();
        if (kind == null) kind = kindOf(repo, revision, files.stream().map(RepoFile::path).toList()).orElse(null);
        return new ModelSet(name, kind, name, "files from " + repo, parts, null, false, List.of());
    }

    /** What {@link ModelKinds#kind} says of the model among a repo's files: its first GGUF, else its first file. */
    private Optional<Kind> kindOf(String repo, String revision, List<String> paths) {
        String model = GgufFiles.models(paths).values().stream().map(p -> p.get(0)).findFirst().orElse(paths.get(0));
        var onDisk = hub.status(ModelSet.of(repo, Kind.CHAT, repo, "files from " + repo,
                new Part("model", List.of(new Source(repo, model, revision))))).paths().get("model");
        return ModelKinds.kind(repo, model, onDisk);
    }

    /**
     * The files that {@code tag} ({@link ModelRef#pick}) or {@code patterns} name (empty when both are absent). A name matches a path or a
     * unique file name; a pattern with {@code * ? [} or {@code {} is a glob over paths. Naming any part of a split
     * GGUF selects all of its parts.
     */
    static List<RepoFile> select(RepoInfo info, String tag, List<String> patterns) {
        List<String> paths = info.files().stream().map(RepoFile::path).toList();
        Map<String, List<String>> models = GgufFiles.models(paths);
        LinkedHashSet<String> chosen = new LinkedHashSet<>();
        if (tag != null) {   // as FornaxHub.fetch picks it, so the reference names the same files in code and here
            try { chosen.addAll(new ModelRef(info.repo(), null, tag).pick(paths)); }
            catch (HubException | IllegalArgumentException e) { throw new Main.Failure(e.getMessage()); }
        }
        for (String p : patterns) {
            List<String> hits;
            if (p.matches(".*[*?\\[{].*")) {
                var glob = FileSystems.getDefault().getPathMatcher("glob:" + p);
                hits = paths.stream().filter(x -> glob.matches(Path.of(x))).toList();
            } else if (paths.contains(p)) {
                hits = List.of(p);
            } else {
                hits = paths.stream().filter(x -> GgufFiles.name(x).equals(p)).toList();
                if (hits.size() > 1) throw new Main.Failure(p + " is ambiguous in " + info.repo() + ":\n  " + String.join("\n  ", hits.stream().map(Fmt::name).toList()));
            }
            if (hits.isEmpty()) throw new Main.Failure("No file " + p + " in " + info.repo() + " at " + info.commit()
                    + (models.isEmpty() ? "" : ". GGUF models there:\n  " + String.join("\n  ", models.keySet().stream().map(Fmt::name).toList())));
            for (String h : hits) {
                var split = models.values().stream().filter(parts -> parts.size() > 1 && parts.contains(h)).findFirst();
                if (split.isPresent()) chosen.addAll(split.get()); else chosen.add(h);
            }
        }
        return chosen.stream().map(x -> info.file(x).orElseThrow()).toList();
    }

    /**
     * No files named: list the repo's GGUF models and, on a terminal, ask which to fetch. A ComfyUI set's parts
     * ({@link ModelFolders#setFolder}) aren't offered, and a repo with nothing else is refused (#889).
     */
    private List<RepoFile> choose(RepoInfo info, String revision) throws IOException {
        Map<String, List<String>> all = GgufFiles.models(info.files().stream().map(RepoFile::path).toList());
        // a ComfyUI set's parts are no models to offer: each runs only beside the others (#889)
        Map<String, List<String>> models = new java.util.LinkedHashMap<>(all);
        models.keySet().removeIf(k -> ModelFolders.setFolder(k).isPresent());
        if (models.isEmpty() && !all.isEmpty()) {
            try { hub.refuseSetParts(info, revision, all.keySet()); }
            catch (IllegalArgumentException e) { throw new Main.Failure(e.getMessage()); }
        }
        if (models.isEmpty()) {
            out.println(info.repo() + " has no GGUF files. Name the files to download. It has:");
            info.files().stream().limit(60).forEach(f -> out.printf("  %-60s %10s%n", Fmt.name(f.path()), Fmt.bytes(f.size())));
            if (info.files().size() > 60) out.println("  ... and " + (info.files().size() - 60) + " more");
            out.println("e.g. fornax pull " + info.repo() + " " + info.files().stream().map(RepoFile::path).filter(Fmt::plain).findFirst().orElse("FILE"));
            return List.of();
        }
        List<String> keys = List.copyOf(models.keySet());
        out.println(info.repo() + " has " + keys.size() + " GGUF model" + (keys.size() == 1 ? "" : "s") + ":");
        for (int i = 0; i < keys.size(); i++) {
            long size = models.get(keys.get(i)).stream().mapToLong(p -> info.file(p).orElseThrow().size()).sum();
            int parts = models.get(keys.get(i)).size();
            out.printf("  %3d  %-60s %10s%s%n", i + 1, Fmt.name(keys.get(i)), Fmt.bytes(size), parts > 1 ? "  (" + parts + " parts)" : "");
        }
        if (!interactive) {
            List<String> plain = keys.stream().filter(Fmt::plain).toList();
            // Q4_K_M first, however a repo writes it: some name their files in lower case (qwen2.5-1.5b-instruct-q4_k_m.gguf)
            String example = plain.stream().filter(k -> k.toUpperCase(Locale.ROOT).contains("Q4_K_M")).findFirst()
                    .orElse(plain.isEmpty() ? "FILE" : plain.get(0));
            out.println("Pick one, e.g.: fornax pull " + info.repo() + ":" + example);
            return List.of();
        }
        out.print("Download which? Numbers separated by spaces, or Enter to cancel: ");
        out.flush();
        String line = in.readLine();
        List<RepoFile> picked = new ArrayList<>();
        if (line == null) return picked;
        for (String tok : line.trim().split("[\\s,]+")) {
            if (tok.isEmpty()) continue;
            int n;
            try { n = Integer.parseInt(tok); } catch (NumberFormatException e) { n = -1; }
            if (n < 1 || n > keys.size()) throw new UsageException("not a number from the list: " + tok);
            for (String p : models.get(keys.get(n - 1))) picked.add(info.file(p).orElseThrow());
        }
        return picked;
    }
}
