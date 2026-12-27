package org.fornax4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * What the models a test declares ({@link Models}) need, by the catalogue's figures in
 * {@code website/src/data/catalog.json} (which CatalogPage writes from {@code ModelCatalog} and the measured peaks in
 * {@code catalogue-benchmarks.json}): a set's measured peak, else its estimate. A Hub file outside the catalogue needs
 * {@link #ESTIMATE_FACTOR} times the files of its repo the test declares, sized by the catalogue, the Hugging Face
 * cache, or the sizes the Hub gave {@code scripts/gpu-tests.sh}; a file in none of them is of unknown size. A test needs the most any one of them needs, not their sum. What it
 * only reads ({@link Models#reads}) needs no GPU memory, and is downloaded all the same.
 */
public final class ModelNeeds {
    /** As {@code CatalogPage.ESTIMATE_FACTOR}: what a model the catalogue hasn't measured is taken to need, times its files. */
    public static final double ESTIMATE_FACTOR = 1.2;

    /** One file of the Hub: a repo and a path in it. */
    public record File(String repo, String path) {
        @Override public String toString() { return repo + "/" + path; }
    }

    /** A catalogue set: its names, what it needs and why, and its files with their sizes and revisions. */
    public record Model(String id, List<String> names, long bytes, String note, Map<File, Long> sizes, Map<File, String> revisions) {
        boolean isNamed(String s) { return names.stream().anyMatch(n -> n.equalsIgnoreCase(s)); }

        /** Its largest file, the one that holds most of its weights: a test that declares it uses the set. */
        File largest() { return sizes.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey(); }
    }

    /**
     * What a test needs: {@code bytes}, unless nothing it loads is of known size ({@link #known} false); why, in words;
     * and whether a file it loads is of unknown size, so that it needs at least that. {@code sets} are the catalogue
     * sets it loads; {@code downloads} the files to download for it, what it loads and what it reads, each with its
     * revision where the entry or the catalogue pins one ({@code null} otherwise); {@code unsized} the files it loads
     * whose size is unknown, which the Hub can tell before they are downloaded.
     */
    public record Need(long bytes, boolean known, boolean atLeast, String why, List<Model> sets, Map<File, String> downloads,
                       List<File> unsized) {}

    private final List<Model> sets;
    /** The size of a file outside the catalogue (in the Hugging Face cache, or as the Hub says), if it is known. */
    private final BiFunction<String, String, OptionalLong> cached;

    ModelNeeds(List<Model> sets, BiFunction<String, String, OptionalLong> cached) {
        this.sets = List.copyOf(sets);
        this.cached = cached;
    }

    /** The catalogue in {@code catalogJson}, with sizes of other files by {@code cached} (the cache's, or the Hub's). */
    public static ModelNeeds read(Path catalogJson, BiFunction<String, String, OptionalLong> cached) throws IOException {
        return parse(Files.readString(catalogJson), cached);
    }

    @SuppressWarnings("unchecked")
    static ModelNeeds parse(String json, BiFunction<String, String, OptionalLong> cached) {
        List<Model> sets = new ArrayList<>();
        for (Object o : (List<Object>) Json.get(Json.parse(json), "models")) {
            Map<String, Object> m = (Map<String, Object>) o;
            List<String> names = new ArrayList<>();
            names.add((String) m.get("id"));
            names.addAll((List<String>) m.getOrDefault("aliases", List.of()));
            Map<File, Long> sizes = new LinkedHashMap<>();
            Map<File, String> revisions = new LinkedHashMap<>();
            for (Object f : (List<Object>) m.get("files")) {
                var file = new File((String) Json.get(f, "repo"), (String) Json.get(f, "file"));
                sizes.put(file, ((Number) Json.get(f, "bytes")).longValue());
                revisions.put(file, (String) Json.get(f, "revision"));
            }
            sets.add(new Model((String) m.get("id"), List.copyOf(names), ((Number) Json.get(m, "memory", "bytes")).longValue(),
                    (String) Json.get(m, "memory", "note"), sizes, revisions));
        }
        return new ModelNeeds(sets, cached);
    }

    /** The Hub file an entry names, {@code org/repo/path} or {@code org/repo/path@revision}, if it names one, not a set. */
    static Optional<File> file(String entry) {
        int slash = entry.indexOf('/'), second = slash < 0 ? -1 : entry.indexOf('/', slash + 1);
        int at = second < 0 ? -1 : entry.indexOf('@', second);
        int end = at < 0 ? entry.length() : at;
        if (second < 0 || second >= end - 1) return Optional.empty();
        return Optional.of(new File(entry.substring(0, second), entry.substring(second + 1, end)));
    }

    /** The revision a Hub file's entry pins it at, {@code org/repo/path@revision}, if it pins one. */
    static Optional<String> revision(String entry) {
        if (file(entry).isEmpty()) return Optional.empty();
        int at = entry.indexOf('@', entry.indexOf('/', entry.indexOf('/') + 1));
        return at < 0 ? Optional.empty() : Optional.of(entry.substring(at + 1));
    }

    /** What's wrong with an entry, if anything: a name the catalogue hasn't got, or an empty revision. */
    Optional<String> problem(String entry) {
        if (file(entry).isPresent() && !entry.endsWith("@") || named(entry).isPresent()) return Optional.empty();
        return Optional.of("\"" + entry + "\" is no catalogue id or alias, nor an org/repo/path[@revision] Hub file");
    }

    /** The set with this id or alias. */
    Optional<Model> named(String name) { return sets.stream().filter(m -> m.isNamed(name)).findFirst(); }

    /** A file's size: the catalogue's, else what {@code cached} knows (its copy's in the cache, or the Hub's). */
    OptionalLong size(File f) {
        var c = sets.stream().filter(m -> m.sizes().containsKey(f)).mapToLong(m -> m.sizes().get(f)).findFirst();
        return c.isPresent() ? c : cached.apply(f.repo(), f.path());
    }

    /** What a test that loads these entries needs, and reads nothing else. */
    public Need need(Set<String> loads) { return need(loads, Set.of()); }

    /**
     * What a test that loads {@code loads} and reads {@code reads} needs: the memory its loads need, and the downloads
     * of both (every file of each set it names, and each other file).
     */
    public Need need(Set<String> loads, Set<String> reads) {
        Map<File, String> downloads = new LinkedHashMap<>();
        Set<Model> used = new LinkedHashSet<>();
        List<File> files = new ArrayList<>();
        for (String e : loads) {
            var f = file(e);
            if (f.isEmpty()) {
                used.add(set(e));
                continue;
            }
            var set = sets.stream().filter(m -> m.largest().equals(f.get())).findFirst();
            if (set.isPresent()) used.add(set.get()); else files.add(f.get());
        }
        for (Model m : used) downloads.putAll(m.revisions());
        for (String e : loads) file(e).filter(files::contains).ifPresent(f -> download(downloads, f, e));
        for (String e : reads) {
            var f = file(e);
            if (f.isPresent()) download(downloads, f.get(), e); else downloads.putAll(set(e).revisions());
        }
        if (loads.isEmpty()) return new Need(0, true, false, "loads no model", List.of(), Collections.unmodifiableMap(downloads), List.of());
        // the other files, by repo: one repo's files are loaded together (a model and its mmproj)
        Map<String, Long> byRepo = new LinkedHashMap<>();
        List<File> unknown = new ArrayList<>();
        for (File f : files) {
            var s = size(f);
            if (s.isPresent()) byRepo.merge(f.repo(), s.getAsLong(), Long::sum); else unknown.add(f);
        }
        var repo = byRepo.entrySet().stream().max(Map.Entry.comparingByValue()).orElse(null);
        Model largest = used.stream().max(Comparator.comparingLong(Model::bytes)).orElse(null);
        if (largest == null && repo == null) {
            return new Need(0, false, true, "files of unknown size: " + unknown, List.of(), Collections.unmodifiableMap(downloads),
                    List.copyOf(unknown));
        }
        long estimate = repo == null ? 0 : Math.round(repo.getValue() * ESTIMATE_FACTOR);
        long bytes;
        String why;
        if (largest != null && largest.bytes() >= estimate) {
            bytes = largest.bytes();
            why = largest.id() + " (" + largest.note() + ")";
        } else {
            bytes = estimate;
            why = ESTIMATE_FACTOR + " × its files of " + repo.getKey() + " (" + gb(repo.getValue()) + "), not a catalogue model";
        }
        if (!unknown.isEmpty()) why += "; files of unknown size: " + unknown;
        return new Need(bytes, true, !unknown.isEmpty(), why, List.copyOf(used), Collections.unmodifiableMap(downloads),
                List.copyOf(unknown));
    }

    /** The set an entry names, or the reason it names none. */
    private Model set(String entry) {
        return named(entry).orElseThrow(() -> new IllegalArgumentException("@Models: " + problem(entry).orElseThrow()));
    }

    /** A file to download at the revision its entry pins, else the catalogue's, else none ({@code null}). */
    private void download(Map<File, String> downloads, File f, String entry) {
        String pinned = revision(entry).orElseGet(() ->
                sets.stream().filter(m -> m.revisions().containsKey(f)).map(m -> m.revisions().get(f)).findFirst().orElse(null));
        if (pinned != null || !downloads.containsKey(f)) downloads.put(f, pinned);
    }

    static String gb(long bytes) { return String.format(Locale.ROOT, "%.1f GB", bytes / (double) (1L << 30)); }
}
