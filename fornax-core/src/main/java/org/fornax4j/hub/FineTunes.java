package org.fornax4j.hub;

import org.fornax4j.Json;
import org.fornax4j.hub.ModelSet.FineTune;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Community fine-tunes of catalogue sets, run as sets of their own (#890): a fine-tune of LTX-2.5, Wan, FLUX or another
 * multi-part image or video set ships some of its parts in a Hugging Face repo, often in several precisions and in
 * ComfyUI's layout, and takes the rest from the base set. {@link FineTuneRef} names one
 * ({@code ltx-2.5-distilled+owner/repo:q8_0}); {@link FornaxHub#fineTune} matches the repo's files to the base's parts and
 * checks each against the base's header before anything is downloaded; a pull pins the set (the repo's commit, each
 * part's sha256) and keeps it here, as a small JSON manifest in the account's {@code sets/} folder
 * ({@link FornaxHome#sets()}), so that its reference names it from then on, offline too, and it is listed, removed and evicted
 * as any set is.
 *
 * <p>A fine-tune behaves as its base wherever the catalogue keys behaviour on a set (steps, guidance, capabilities,
 * the video recipe: {@link ModelCatalog#base}). Its parts are the base's model's, of the same shapes, so what was
 * measured and tuned for the base holds for it.
 */
public final class FineTunes {
    /** The kinds of set a fine-tune can be of: the multi-part image and video sets stable-diffusion.cpp runs. */
    static final java.util.Set<ModelSet.Kind> KINDS = java.util.EnumSet.of(ModelSet.Kind.IMAGE, ModelSet.Kind.VIDEO);

    private final Path dir;

    /** The fine-tunes kept in {@code dir}, a {@code sets/} folder. */
    public FineTunes(Path dir) { this.dir = dir; }

    /** The fine-tunes in the usual place: {@link FornaxHome#sets()}, the account's own. */
    public static FineTunes standard() { return new FineTunes(FornaxHome.sets()); }

    /** The folder the manifests are kept in. */
    public Path dir() { return dir; }

    // ---- saved sets ----

    /**
     * The fine-tune {@code name} names, if a pull has kept it: by its reference, or by the short name a pull gave it
     * ({@link #name(ModelSet, String, Collection)}); from its manifest alone, never the Hub. Empty for a name that is
     * neither, one whose base isn't in {@code catalogue}, or one not kept here.
     */
    public Optional<ModelSet> saved(String name, Collection<ModelSet> catalogue) {
        if (name == null) return Optional.empty();
        Optional<FineTuneRef> ref = FineTuneRef.tryParse(name);
        if (ref.isEmpty()) return byName(name, catalogue);
        Optional<ModelSet> base = base(ref.get(), catalogue);
        if (base.isEmpty()) return Optional.empty();
        return read(manifest(ref.get().withBase(base.get().id())), catalogue)
                .filter(m -> m.id().equals(ref.get().withBase(base.get().id()).toString()));
    }

    /** Every fine-tune kept here whose base is in {@code catalogue}, by reference; a manifest that can't be read is passed over. */
    public List<ModelSet> saved(Collection<ModelSet> catalogue) {
        List<ModelSet> out = new ArrayList<>();
        for (Path p : manifests()) read(p, catalogue).ifPresent(out::add);   // a folder that can't be listed offers none
        out.sort(java.util.Comparator.comparing(ModelSet::id));
        return List.copyOf(out);
    }

    /**
     * Keeps a fine-tune, pinned, as a pull must: its manifest records its reference, base, repo and commit, variant and
     * kept roles, and each part's repo, path, revision and sha256 ({@code sha256s} by role, for a part whose source names
     * none; null where it isn't known). Written whole and then moved into place, so a reader never sees half of one, and
     * only where it isn't on disk as it is: a manifest of the same reference is replaced (the last pull of it is the
     * set), and one already as it would be written needs no write.
     *
     * @throws HubException {@link HubException.Reason#CACHE_NOT_WRITABLE} when it can't be written: a pull that keeps
     *         no set must not seem to have kept one
     */
    void save(ModelSet set, Map<String, String> sha256s) throws IOException {
        FineTune ft = set.fineTune();
        if (ft == null) throw new IllegalArgumentException(set.id() + " isn't a fine-tune");
        Path target = manifest(ft.reference());
        String json = json(set, ft, sha256s, nameIn(target).orElse(null));   // a pull again keeps the name given
        try {
            if (json.equals(Files.readString(target, StandardCharsets.UTF_8))) return;
        } catch (IOException | RuntimeException absentOrDamaged) { /* written below */ }
        try {
            // under the names' lock, the name read again: one given since (another pull's) is kept, not written over
            locked(() -> {
                write(target, json(set, ft, sha256s, nameIn(target).orElse(null)));
                return null;
            });
        } catch (IOException e) {
            throw new HubException(HubException.Reason.CACHE_NOT_WRITABLE, null, set.id() + " couldn't be saved under " + dir
                    + " (" + CacheLayout.why(e) + "), so its reference doesn't name it: make that folder writable, or name a"
                    + " writable one to the hub (FornaxHub.Builder.sets), and pull it again");
        }
    }

    /**
     * {@link #save} for a lookup or a run ({@link FornaxHub#set}, {@link FornaxHub#fetch}): the set found is the one to
     * run, kept or not, so a home that can't be written (read-only, another user's) is logged, never a failure.
     */
    void keep(ModelSet set, Map<String, String> sha256s) {
        try {
            save(set, sha256s);
        } catch (IOException e) {
            System.getLogger(FineTunes.class.getPackageName()).log(System.Logger.Level.WARNING, e.getMessage()
                    + ". Running it as assembled now");
        }
    }

    /**
     * A manifest written whole and then moved into place, so a reader never sees half of one; a temporary file of its
     * own, so two pulls of one reference at once each move a whole manifest into place.
     */
    private void write(Path target, String json) throws IOException {
        Path tmp = Files.createTempFile(dir, target.getFileName().toString(), ".tmp");
        try {
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** What changes a manifest's name, or writes one that may have a name: never two at once, in this JVM or another. */
    private <T> T locked(Locked<T> work) throws IOException {
        synchronized (NAMING) {   // a file lock is the process's: the JVM's threads are kept apart first
            Files.createDirectories(dir);
            try (var ch = java.nio.channels.FileChannel.open(dir.resolve(LOCK), java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE); var lock = ch.lock()) {
                return work.run();
            }
        }
    }

    private interface Locked<T> { T run() throws IOException; }

    /** The manifest {@link #save} writes. */
    private static String json(ModelSet set, FineTune ft, Map<String, String> sha256s, String name) {
        StringBuilder b = new StringBuilder("{\n");
        b.append("  \"reference\": ").append(Json.quote(set.id())).append(",\n");
        if (name != null) b.append("  \"name\": ").append(Json.quote(name)).append(",\n");
        b.append("  \"base\": ").append(Json.quote(ft.base())).append(",\n");
        b.append("  \"repo\": ").append(Json.quote(ft.repo())).append(",\n");
        b.append("  \"revision\": ").append(ft.revision() == null ? "null" : Json.quote(ft.revision())).append(",\n");
        b.append("  \"commit\": ").append(Json.quote(ft.commit())).append(",\n");
        b.append("  \"variant\": ").append(ft.variant() == null ? "null" : Json.quote(ft.variant())).append(",\n");
        b.append("  \"kept\": [").append(String.join(", ", ft.kept().stream().map(Json::quote).toList())).append("],\n");
        b.append("  \"parts\": {");
        for (int i = 0; i < set.parts().size(); i++) {
            Part p = set.parts().get(i);
            Source s = p.primary();
            String sha = s.sha256() != null ? s.sha256() : sha256s.get(p.role());
            if (sha != null && (!CacheLayout.isSha256(sha) || !CacheLayout.isCommit(s.revision()))) sha = null;
            b.append(i == 0 ? "\n" : ",\n").append("    ").append(Json.quote(p.role())).append(": {\"repo\": ")
                    .append(Json.quote(s.repo())).append(", \"path\": ").append(Json.quote(s.file()))
                    .append(", \"revision\": ").append(Json.quote(s.revision())).append(", \"sha256\": ")
                    .append(sha == null ? "null" : Json.quote(sha)).append('}');
        }
        b.append("\n  }\n}\n");
        return b.toString();
    }

    /** Deletes a fine-tune's manifest, once its files are gone ({@link FornaxHub#evict}); whether there was one. */
    boolean forget(ModelSet set) throws IOException {
        return set.fineTune() != null && Files.deleteIfExists(manifest(set.fineTune().reference()));
    }

    /**
     * The manifest of a reference, its base written as the base's id: a file name of the reference's own characters
     * where they are safe in one, and a hash of the whole, so that two references never share a file.
     */
    Path manifest(FineTuneRef ref) {
        String id = ref.toString();
        String safe = id.replace("/", "--").replaceAll("[^A-Za-z0-9._+@-]", "_");
        if (safe.length() > 120) safe = safe.substring(0, 120);
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
            return dir.resolve(safe + "." + HexFormat.of().formatHex(h, 0, 4) + ".json");
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** The set a manifest keeps, or empty for one that is missing, damaged, or of a base no longer in the catalogue. */
    private static Optional<ModelSet> read(Path manifest, Collection<ModelSet> catalogue) {
        try {
            Object json = Json.parse(Files.readString(manifest, StandardCharsets.UTF_8));
            if (!(Json.get(json, "base") instanceof String baseId) || !(Json.get(json, "repo") instanceof String repo)
                    || !(Json.get(json, "commit") instanceof String commit) || !(Json.get(json, "parts") instanceof Map<?, ?> parts))
                return Optional.empty();
            ModelSet base = catalogue.stream().filter(m -> m.id().equals(baseId)).findFirst().orElse(null);
            if (base == null) return Optional.empty();
            List<String> kept = new ArrayList<>();
            if (Json.get(json, "kept") instanceof List<?> k) for (Object o : k) if (o instanceof String s) kept.add(s);
            FineTune ft = new FineTune(baseId, repo, Json.get(json, "revision") instanceof String r ? r : null, commit,
                    Json.get(json, "variant") instanceof String v ? v : null, kept);
            Map<String, Source> sources = new LinkedHashMap<>();
            for (Part p : base.parts()) {
                // a part the base gained in a later release than the pull's: the fine-tune had none of it, so the base's
                if (!parts.containsKey(p.role())) continue;
                if (!(parts.get(p.role()) instanceof Map<?, ?> s) || !(s.get("repo") instanceof String r)
                        || !(s.get("path") instanceof String path) || !(s.get("revision") instanceof String rev)
                        || RepoIndex.CONTROL.matcher(path).find() || RepoIndex.CONTROL.matcher(rev).find())
                    return Optional.empty();   // a path the Hub's list would have passed over (RepoInfo) names no part
                sources.put(p.role(), new Source(r, path, rev, s.get("sha256") instanceof String sha ? sha : null));
            }
            return Optional.of(assemble(base, ft, sources));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException | RuntimeException e) {   // damaged, or naming what no set can be: not a set to offer
            return Optional.empty();
        }
    }

    // ---- short names (#931) ----

    /**
     * What a short name may be: lower-case letters, digits, {@code .}, {@code _} and {@code -}, starting with a letter
     * or digit, 64 at most; never a reference ({@code /}, {@code +}, {@code :} or {@code @}).
     */
    static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");

    /**
     * The file in the folder whose lock is held while a manifest is written ({@link #locked}): left behind, so that
     * {@link org.fornax4j.api.SharedLocations#holdsSets}, asking whether a folder has sets, passes over it
     * ({@link org.fornax4j.api.SharedLocations#SETS_LOCK}, the name's one home).
     */
    static final String LOCK = org.fornax4j.api.SharedLocations.SETS_LOCK;

    /** The names' lock held by one thread of this JVM at a time (a file lock is the process's): {@link #locked}. */
    private static final Object NAMING = new Object();

    /**
     * The short name a pull gave the fine-tune kept as {@code set}; empty for none, one not kept here as a set of
     * {@code catalogue}, a name another manifest claims first (two given one by hand, say), or a catalogue set's: the name
     * says the set it finds, in a listing as in a lookup.
     */
    public Optional<String> nameOf(ModelSet set, Collection<ModelSet> catalogue) {
        if (set.fineTune() == null) return Optional.empty();
        return nameIn(manifest(set.fineTune().reference())).filter(n -> set.id().equals(names(catalogue).get(n)));
    }

    /**
     * Gives the fine-tune kept as {@code set} a short name, so that it can be named by it wherever its reference can be:
     * {@code asked} where given ({@code --as}), else the one it has, else one made from its repo's name
     * ({@code some-org/ltx-2.5-finetune} is {@code ltx-2.5-finetune}), made unique with its variant, then a number. One
     * name a set: a name asked for replaces the one it had. Under a lock, so two pulls at once never give one name twice.
     *
     * @return the name it has now
     * @throws IllegalArgumentException for a name asked for that can't be one ({@link #nameRefusal})
     * @throws IOException where its manifest can't be read or written
     */
    public String name(ModelSet set, String asked, Collection<ModelSet> catalogue) throws IOException {
        FineTune ft = set.fineTune();
        if (ft == null) throw new IllegalArgumentException(set.id() + " isn't a fine-tune");
        Path target = manifest(ft.reference());
        Optional<String> has = nameOf(set, catalogue);   // named as asked already: nothing to write, so no lock (a read-only home)
        if (has.isPresent() && (asked == null || asked.equals(has.get()))) return has.get();
        return locked(() -> {
            Optional<String> had = nameOf(set, catalogue);
            if (asked == null && had.isPresent()) return had.get();
            Map<String, String> taken = names(catalogue);
            String name;
            if (asked != null) {
                String why = nameRefusal(asked, set.id(), taken, catalogue);
                if (why != null) throw new IllegalArgumentException(why);
                name = asked;
            } else {
                name = unique(derived(ft), ft.variant(), set.id(), taken, catalogue);
            }
            if (had.isPresent() && had.get().equals(name)) return name;
            // the manifest as kept, written again with the name: its parts' sha256s are in its sources
            ModelSet kept = read(target, catalogue).orElseThrow(() -> new IOException(set.id() + " isn't kept in " + dir
                    + ", so it can't be named: pull it first"));
            write(target, json(kept, kept.fineTune(), Map.of(), name));
            return name;
        });
    }

    /**
     * Why {@code asked} can't name the set {@code reference}: not a name's shape, a catalogue set's id or alias, or
     * another kept fine-tune's name; null where it can. What {@code --as} is checked by before anything is downloaded.
     */
    public String nameRefusal(String asked, String reference, Collection<ModelSet> catalogue) {
        return nameRefusal(asked, reference, names(catalogue), catalogue);
    }

    private static String nameRefusal(String asked, String reference, Map<String, String> taken, Collection<ModelSet> catalogue) {
        if (!NAME.matcher(asked).matches())
            return "\"" + asked + "\" can't be a name: use lower-case letters, digits, '.', '_' and '-' (64 at most), "
                    + "starting with a letter or digit";
        if (catalogue.stream().anyMatch(m -> m.isNamed(asked))) return asked + " is a catalogue set's name: pick another with --as";
        String other = taken.get(asked);
        if (other != null && !other.equals(reference))
            return asked + " names " + other + " already: pick another with --as, or remove that one first (fornax rm " + asked + ")";
        return null;
    }

    /** A name made from the repo's: its part after the owner, lower-case, any other character a {@code -}. */
    static String derived(FineTune ft) {
        String n = ft.repo().substring(ft.repo().indexOf('/') + 1).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-")
                .replaceAll("^[^a-z0-9]+", "");
        if (n.length() > 64) n = n.substring(0, 64);
        return n.isEmpty() ? "fine-tune" : n;
    }

    /**
     * {@code name}, else with the variant, else with a number: the first that isn't another's. A variant given as
     * {@code --variant} may hold what a name can't (a space): that is a {@code -}, as in {@link #derived}.
     */
    static String unique(String name, String variant, String reference, Map<String, String> taken,
                                 Collection<ModelSet> catalogue) {
        List<String> tries = new ArrayList<>(List.of(name));
        if (variant != null) tries.add(name + "-" + variant.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-"));
        String last = tries.get(tries.size() - 1);
        for (int i = 2; i < 1000; i++) tries.add(last + "-" + i);
        for (String t : tries) {
            String n = t.length() > 64 ? t.substring(t.length() - 64).replaceAll("^[^a-z0-9]+", "") : t;
            if (nameRefusal(n, reference, taken, catalogue) == null) return n;
        }
        throw new IllegalStateException("no name left for " + reference);
    }

    /**
     * Every short name given here, to the reference it names; a manifest no set of {@code catalogue} is read from names
     * nothing (what no lookup, listing or rm finds keeps no name from another), a name two claim is the first's in
     * order, as {@link #byName} finds it, and a catalogue set's name (one a later release added) is that set's, as a
     * lookup takes the catalogue's first.
     */
    private Map<String, String> names(Collection<ModelSet> catalogue) {
        Map<String, String> out = new java.util.TreeMap<>();
        for (Path p : manifests()) {
            Optional<String> n = nameIn(p).filter(x -> catalogue.stream().noneMatch(m -> m.isNamed(x)));
            if (n.isPresent()) read(p, catalogue).ifPresent(m -> out.putIfAbsent(n.get(), m.id()));
        }
        return out;
    }

    /** The fine-tune kept here that a short name names; empty for a name that is no name's shape, or none's. */
    private Optional<ModelSet> byName(String name, Collection<ModelSet> catalogue) {
        String n = name.strip().toLowerCase(Locale.ROOT);
        if (!NAME.matcher(n).matches()) return Optional.empty();
        String reference = names(catalogue).get(n);   // by its reference, as the name is told apart from others' (nameOf)
        return reference == null || FineTuneRef.tryParse(reference).isEmpty() ? Optional.empty() : saved(reference, catalogue);
    }

    /** The manifests kept here, in order; none where the folder can't be listed. */
    private List<Path> manifests() {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> l = Files.list(dir)) {
            return l.filter(f -> f.getFileName().toString().endsWith(".json")).sorted().toList();
        } catch (IOException | java.io.UncheckedIOException e) {   // the stream throws the latter as it lists
            return List.of();
        }
    }

    /** The short name a manifest records; empty for none, or one that can't be read or isn't a name's shape. */
    private static Optional<String> nameIn(Path manifest) {
        try {
            return Json.get(Json.parse(Files.readString(manifest, StandardCharsets.UTF_8)), "name") instanceof String n
                    && NAME.matcher(n).matches() ? Optional.of(n) : Optional.empty();
        } catch (IOException | RuntimeException absentOrDamaged) {
            return Optional.empty();
        }
    }

    // ---- the set ----

    /** The catalogue set a reference's base names, by id or alias, if it is one a fine-tune can be of. */
    static Optional<ModelSet> base(FineTuneRef ref, Collection<ModelSet> catalogue) {
        return catalogue.stream().filter(m -> m.isNamed(ref.base().strip())).findFirst();
    }

    /**
     * The fine-tune as a set: its id the reference (its base by id), its kind, engine, capabilities and chat defaults the base's, a
     * title that names the base, the repo and the variant, and the base's license with a note that the fine-tune's own
     * applies to its parts. A role whose source is the base's own part's file is the base's part, every source of it.
     */
    static ModelSet assemble(ModelSet base, FineTune ft, Map<String, Source> sources) {
        List<Part> parts = new ArrayList<>();
        boolean gated = false;
        for (Part p : base.parts()) {
            Source s = sources.get(p.role());
            Source b = p.primary();
            boolean basePart = s == null || s.repo().equals(b.repo()) && s.file().equals(b.file()) && s.revision().equals(b.revision());
            parts.add(basePart ? p : new Part(p.role(), List.of(s)));
            gated |= basePart && base.gated();
        }
        return new ModelSet(ft.reference().toString(), base.kind(), title(base, ft), base.engine(), parts, license(base, ft),
                gated, List.of(), base.capabilities(), List.of(), ft, base.chatDefaults());
    }

    /**
     * A fine-tune's title: its base's, without the note in parentheses, then the repo, the revision it names and the
     * variant, and that it is a fine-tune: "LTX-2.5 22B distilled, owner/repo Q8_0 (fine-tune)". The base's last word of
     * its id ({@code distilled}, {@code dev}, {@code turbo}) is added where its title lacks it, so the fine-tunes of two
     * sets of one model are told apart.
     */
    static String title(ModelSet base, FineTune ft) {
        String name = base.title().replaceFirst("\\s*\\([^)]*\\)$", "");
        String word = base.id().substring(base.id().lastIndexOf('-') + 1);
        if (word.matches("[a-z]+") && !name.toLowerCase(Locale.ROOT).contains(word)) name += " " + word;
        return name + ", " + ft.repo() + (ft.revision() == null ? "" : "@" + ft.revision())
                + (ft.variant() == null ? "" : " " + ft.variant().toUpperCase(Locale.ROOT)) + " (fine-tune)";
    }

    /** The base's license, where it has one, and the fine-tune's own, which its repo's card states. */
    static String license(ModelSet base, FineTune ft) {
        return (base.license() == null ? "" : base.license() + "; ") + "the fine-tune's own license, on " + ft.repo()
                + "'s model card, applies to its parts too";
    }

    /** What is said wherever the base's part is offered in place of a fine-tune's own that doesn't load. */
    public static final String MAY_DIFFER = "results may differ from the fine-tune as published";

    /**
     * A fine-tunable set's part in words, for a person: "text encoder" for its {@code llm} or {@code text_encoder},
     * "VAE", "audio VAE", "diffusion model"; any other role as its name, spaced.
     */
    public static String roleNoun(String role) {
        return switch (role) {
            case "llm", "text_encoder" -> "text encoder";
            case "vae" -> "VAE";
            case "audio_vae" -> "audio VAE";
            default -> role.replace('_', ' ');
        };
    }

    /**
     * The parts whose base part a pull takes instead, in words, leaving out those {@code kept} keeps already: what a
     * refusal and an offer's option both say ("text encoder and audio VAE").
     */
    public static String insteadWords(java.util.Collection<String> roles, java.util.Collection<String> kept) {
        return roleNouns(roles.stream().filter(r -> !kept.contains(r)).toList());
    }

    /** Roles in words, as a sentence lists them: "text encoder", "VAE and text encoder", "VAE, audio VAE and text encoder". */
    public static String roleNouns(java.util.Collection<String> roles) {
        List<String> w = roles.stream().map(FineTunes::roleNoun).toList();
        return w.size() < 2 ? String.join("", w) : String.join(", ", w.subList(0, w.size() - 1)) + " and " + w.get(w.size() - 1);
    }
}
