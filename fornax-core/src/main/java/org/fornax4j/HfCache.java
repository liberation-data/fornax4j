package org.fornax4j;

import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufFiles;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Finds files already downloaded into a Hugging Face hub cache (for example with {@code fornax pull} or
 * {@code hf download}).
 * To download them too, or find them in a ComfyUI models folder, see {@link org.fornax4j.hub.FornaxHub}.
 *
 * <p>Cache location: {@code HF_HUB_CACHE}, else {@code $HF_HOME/hub}, else {@code $XDG_CACHE_HOME/huggingface/hub},
 * else {@code ~/.cache/huggingface/hub}, as {@code huggingface_hub} has it (a leading {@code ~} is the home directory).
 */
public final class HfCache {
    private HfCache() {}

    /**
     * The suffix of a copy into a snapshot not yet whole: where links fail, {@link FornaxHub} copies a blob to
     * {@code <path>.copying} and moves it to {@code <path>} once it is. Not a file of the repo.
     */
    public static final String COPYING = ".copying";

    public static Path root() { return root(System::getenv); }

    /** {@link #root()} as the environment {@code env} has it. */
    public static Path root(java.util.function.Function<String, String> env) {
        String hub = env.apply("HF_HUB_CACHE");
        return hub != null && !hub.isBlank() ? expandHome(hub) : home(env).resolve("hub");
    }

    /**
     * Where {@code huggingface_hub} keeps its files (the cache, the token): {@code HF_HOME}, else
     * {@code $XDG_CACHE_HOME/huggingface}, else {@code ~/.cache/huggingface}.
     */
    public static Path home() { return home(System::getenv); }

    /** {@link #home()} as the environment {@code env} has it. */
    public static Path home(java.util.function.Function<String, String> env) {
        String home = env.apply("HF_HOME");
        if (home != null && !home.isBlank()) return expandHome(home);
        String xdg = env.apply("XDG_CACHE_HOME");
        return (xdg != null && !xdg.isBlank() ? expandHome(xdg) : Path.of(System.getProperty("user.home"), ".cache")).resolve("huggingface");
    }

    /**
     * Which variable of {@code env} names {@link #root(java.util.function.Function)}: {@code HF_HUB_CACHE},
     * {@code HF_HOME}, {@code XDG_CACHE_HOME}, or null for none (the default, {@code ~/.cache/huggingface/hub}).
     */
    public static String rootVariable(java.util.function.Function<String, String> env) {
        for (String name : new String[] {"HF_HUB_CACHE", "HF_HOME", "XDG_CACHE_HOME"}) {
            String v = env.apply(name);
            if (v != null && !v.isBlank()) return name;
        }
        return null;
    }

    /** The path, with a leading {@code ~} as the home directory, as Python's {@code expanduser} reads it. */
    public static Path expandHome(String path) {
        String p = path.trim();
        if (p.equals("~") || p.startsWith("~/") || p.startsWith("~" + java.io.File.separator))
            return Path.of(System.getProperty("user.home") + p.substring(1));
        return Path.of(p);
    }

    /** {@link #find(Path, String, String)} in the cache at {@link #root()}. */
    public static Optional<Path> find(String repo, String path) { return find(root(), repo, path); }

    /**
     * The file at {@code path} of {@code repo} (e.g. "unsloth/Qwen3-4B-GGUF") in the cache at {@code root}, as
     * {@link FornaxHub} finds it, so that what an engine loads is what the hub's status calls present. A file in
     * {@link ModelCatalog} is the one it is pinned to: its commit's, or the blob of its sha256 in another snapshot, and
     * not another version at that path. Any other is in the snapshot {@code refs/main} names, else any.
     *
     * @throws IllegalArgumentException when {@code repo} isn't {@code org/name} or {@code path} leaves the repo, as
     *         {@link Source} has them
     */
    public static Optional<Path> find(Path root, String repo, String path) {
        return ModelCatalog.source(repo, path).orElseGet(() -> new Source(repo, path)).in(root);
    }

    /**
     * A file by its {@link Source}, in the cache at {@link #root()}, found as {@link Source#in} finds it: at a commit,
     * that commit's file or another commit's link to the blob of its sha256; at a branch, the snapshot the branch's ref
     * names, then main's, then any.
     * For a file whose Source is known, such as one pinned outside the catalogue.
     */
    public static Optional<Path> find(Source source) { return find(root(), source); }

    /** {@link #find(Source)} in the cache at {@code root}. */
    public static Optional<Path> find(Path root, Source source) { return source.in(root); }

    /**
     * Like {@link #find} but fails with the command that fetches the file ({@link #fetchCommand(String, String...)}):
     * {@code fornax pull} for a catalogue model's, else {@code hf download} at the commit the catalogue pins it to,
     * since another version at that path isn't it.
     */
    public static Path require(String repo, String path) { return require(root(), ModelFolders.configured(), repo, path); }

    /** {@link #require(String, String)} in the cache at {@code root}, with these model folders, for tests. */
    static Path require(Path root, ModelFolders folders, String repo, String path) {
        return find(root, repo, path).orElseThrow(() -> missing(root, repo, path, fetchCommand(root, folders, repo, path)));
    }

    /**
     * Like {@link #find(Source)} but fails with the command that fetches it ({@link #fetchCommand(Source, Source...)}).
     */
    public static Path require(Source source) { return require(root(), ModelFolders.configured(), source); }

    /** {@link #require(Source)} in the cache at {@code root}, with these model folders, for tests. */
    static Path require(Path root, ModelFolders folders, Source source) {
        return find(root, source).orElseThrow(() -> missing(root, source.repo(), source.file(),
                fetchCommand(root, folders, List.of(source))));
    }

    private static IllegalStateException missing(Path root, String repo, String path, String command) {
        return new IllegalStateException("Not in the Hugging Face cache (" + root + "): " + repo + " " + path
                + "\n  fetch it with: " + command);
    }

    /**
     * The command that fetches files of {@code repo}, for a message that tells someone how to get a missing model:
     * {@code fornax pull <name>} when a {@link ModelCatalog} set pulls them all ({@link ModelCatalog#pulling}), the
     * name a user of Fornax4j knows the model by, else {@link #downloadCommand(String, String...)}. Both fetch the file
     * {@link #find} looks for, into the same cache. A part already on disk as another copy (another repo's, or one in a
     * {@link ModelFolders model folder}) is what a pull takes instead of downloading, so for its file it's
     * {@code hf download}.
     */
    public static String fetchCommand(String repo, String... paths) {
        return fetchCommand(root(), ModelFolders.configured(), repo, paths);
    }

    /** {@link #fetchCommand(String, String...)} in the cache at {@code root}, with these model folders, for tests. */
    static String fetchCommand(Path root, ModelFolders folders, String repo, String... paths) {
        List<Source> files = Stream.of(paths)
                .map(p -> ModelCatalog.source(repo, p).orElseGet(() -> new Source(repo, p))).toList();
        return pullCommand(root, folders, files).orElseGet(() -> downloadCommand(repo, paths));
    }

    /**
     * {@link #fetchCommand(String, String...)} for files by their {@link Source}: {@code fornax pull <name>} when a
     * catalogue set pulls them at their revision, else {@link #downloadCommand(Source, Source...)}.
     */
    public static String fetchCommand(Source first, Source... more) {
        List<Source> files = new ArrayList<>(List.of(first));
        files.addAll(List.of(more));
        return fetchCommand(root(), ModelFolders.configured(), files);
    }

    private static String fetchCommand(Path root, ModelFolders folders, List<Source> files) {
        return pullCommand(root, folders, files)
                .orElseGet(() -> downloadCommand(files.getFirst(), files.subList(1, files.size()).toArray(Source[]::new)));
    }

    private static Optional<String> pullCommand(Path root, ModelFolders folders, List<Source> files) {
        return ModelCatalog.pulling(files).filter(m -> files.stream().allMatch(f -> pullFetches(root, folders, m, f)))
                .map(m -> "fornax pull " + m.id());
    }

    /**
     * Whether pulling {@code set} leaves {@code file} where {@link #find} looks: not when the file isn't there but its
     * part is, as another repo's copy or in a model folder, which {@link FornaxHub#pull} takes and downloads nothing.
     */
    private static boolean pullFetches(Path root, ModelFolders folders, ModelSet set, Source file) {
        if (file.in(root).isPresent()) return true;
        Part part = set.parts().stream()
                .filter(p -> p.primary().repo().equals(file.repo()) && p.primary().file().equals(file.file()))
                .findFirst().orElseThrow();
        return part.sources().stream().allMatch(s -> s.in(root).isEmpty()) && folders.find(part).isEmpty();
    }

    /**
     * The {@code hf download} command for files of {@code repo}: at the commit the catalogue pins them to, when they are
     * catalogue files (a repo's files are all at one commit), so what it fetches is what {@link #find} looks for.
     */
    public static String downloadCommand(String repo, String... paths) {
        String revision = paths.length == 0 ? "" : ModelCatalog.source(repo, paths[0]).map(s -> " --revision " + s.revision()).orElse("");
        return "hf download " + repo + " " + String.join(" ", paths) + revision;
    }

    /**
     * The {@code hf download} command for these files, of one repo at one revision (a vision model's GGUF and its
     * mmproj, say): with {@code --revision} unless that is {@code main}, so what it fetches is what
     * {@link #find(Source)} looks for.
     *
     * @throws IllegalArgumentException for files of different repos or revisions, which one command can't fetch
     */
    public static String downloadCommand(Source first, Source... more) {
        List<String> files = new ArrayList<>(List.of(first.file()));
        for (Source s : more) {
            if (!s.repo().equals(first.repo()) || !s.revision().equals(first.revision()))
                throw new IllegalArgumentException("one command fetches one repo at one revision: " + first + ", " + s);
            files.add(s.file());
        }
        return "hf download " + first.repo() + " " + String.join(" ", files)
                + (first.revision().equals("main") ? "" : " --revision " + first.revision());
    }

    /** The first of several (repo, path) pairs that is present; pairs are given flat: repo1, path1, repo2, path2... */
    public static Path requireAny(String... repoPathPairs) {
        for (int i = 0; i + 1 < repoPathPairs.length; i += 2) {
            Optional<Path> p = find(repoPathPairs[i], repoPathPairs[i + 1]);
            if (p.isPresent()) return p.get();
        }
        return require(repoPathPairs[0], repoPathPairs[1]);
    }

    /** The model repos ({@code "org/name"}) in the cache at {@code root}, sorted ignoring case. */
    public static List<String> repos(Path root) {
        if (!Files.isDirectory(root)) return List.of();
        try (Stream<Path> s = Files.list(root)) {
            List<String> out = new ArrayList<>();
            s.map(p -> repoOf(p.getFileName().toString())).filter(r -> r != null).sorted(String.CASE_INSENSITIVE_ORDER)
                    .forEach(out::add);
            return out;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /**
     * Every complete file of {@code repo} in the cache at {@code root}, by its path in the repo, in path order. A path in
     * several snapshots is the one in the snapshot {@code refs/main} names, else in the first other. A link whose blob
     * isn't there (a download still in progress) doesn't count, nor does a copy into the snapshot not yet whole.
     */
    public static Map<String, Path> files(Path root, String repo) {
        Path snapshots = root.resolve("models--" + repo.replace("/", "--")).resolve("snapshots");
        if (!Files.isDirectory(snapshots)) return Map.of();
        String main = "";
        try {
            Path ref = snapshots.resolveSibling("refs").resolve("main");
            if (Files.isRegularFile(ref)) main = Files.readString(ref).trim();
        } catch (IOException e) { throw new UncheckedIOException(e); }
        String head = main;
        Map<String, Path> byPath = new LinkedHashMap<>();
        try (Stream<Path> s = Files.list(snapshots)) {
            List<Path> snaps = s.filter(Files::isDirectory)
                    .sorted(Comparator.comparing((Path p) -> !p.getFileName().toString().equals(head)).thenComparing(Path::toString))
                    .toList();
            for (Path snap : snaps) snapshotFiles(snap).forEach(byPath::putIfAbsent);
        } catch (IOException e) { throw new UncheckedIOException(e); }
        Map<String, Path> sorted = new LinkedHashMap<>();
        byPath.keySet().stream().sorted().forEach(k -> sorted.put(k, byPath.get(k)));
        return sorted;
    }

    /**
     * Every complete file in one snapshot folder ({@code snapshots/<commit>}), by its path in the repo, in path order: what
     * {@link #files} and {@link FornaxHub} count as there. A link whose blob isn't there (a download still in progress)
     * doesn't count, nor does a copy into the snapshot not yet whole ({@code <path>.copying}).
     */
    public static Map<String, Path> snapshotFiles(Path snapshot) {
        Map<String, Path> out = new LinkedHashMap<>();
        if (!Files.isDirectory(snapshot)) return out;
        try (Stream<Path> w = Files.walk(snapshot)) {
            for (Path f : w.filter(Files::isRegularFile).filter(x -> !x.getFileName().toString().endsWith(COPYING))
                    .sorted().toList())   // follows links; drops dangling ones
                out.put(snapshot.relativize(f).toString().replace('\\', '/'), f);
        } catch (IOException e) { throw new UncheckedIOException(e); }
        return out;
    }

    /**
     * A GGUF model in the cache: its repo, the file to load (a split model's first part) by its path in the repo, and
     * every file it needs, by path, in order.
     *
     * @param named whether {@link #reference} names this model alone, so {@code fornax} loads it by that reference: not
     *              a file at the repo's root whose name a file in one of its folders shares, as a reference's tag that is
     *              a file's name takes either ({@link GgufFiles#match})
     */
    public record GgufModel(String repo, String file, Map<String, Path> parts, boolean named) {
        /**
         * The reference that loads it, {@code org/name:file}: the form {@code fornax pull}'s "Try it" line,
         * {@code fornax list} and a load by reference all take, at the cache's default revision ({@link #files}).
         */
        public String reference() { return repo + ":" + file; }

        /** The file to load, on disk. */
        public Path gguf() { return parts.get(file); }
    }

    /**
     * Every complete GGUF model in the cache at {@code root}, by repo and then path, as {@link #files} has each repo's
     * files: a split model once, by its first part, and only with every part there; a vision or audio model's projector
     * ({@link GgufFiles#isAuxiliary}) not as a model of its own, as no loader takes one alone. What {@code fornax list}
     * and {@code LocalModels}' listing (#747) both start from, so the two find the same models.
     *
     * @throws UncheckedIOException when the cache, or a repo in it, can't be read
     */
    public static List<GgufModel> ggufModels(Path root) { return ggufModels(root, false); }

    /**
     * {@link #ggufModels(Path)}, passing over a repo that can't be read (its permissions, or removed while this walks
     * it) with {@code skipUnreadable}, as a listing that says what it can does, so one repo doesn't hide the others.
     *
     * @throws UncheckedIOException when the cache can't be read, or, without {@code skipUnreadable}, a repo in it
     */
    public static List<GgufModel> ggufModels(Path root, boolean skipUnreadable) {
        List<GgufModel> out = new ArrayList<>();
        for (String repo : repos(root)) {
            Map<String, Path> files;
            try { files = files(root, repo); }
            catch (UncheckedIOException e) {
                if (skipUnreadable) continue;
                throw e;
            }
            Map<String, List<String>> models = GgufFiles.models(files.keySet());
            for (var e : models.entrySet()) {
                List<String> all = GgufFiles.allParts(e.getValue());
                if (!files.keySet().containsAll(all)) continue;   // a split model with a part still to come
                Map<String, Path> parts = new LinkedHashMap<>();
                for (String p : all) parts.put(p, files.get(p));
                boolean named = GgufFiles.match(models, e.getKey()).equals(List.of(e.getKey()));
                out.add(new GgufModel(repo, e.getKey(), Collections.unmodifiableMap(parts), named));
            }
        }
        return out;
    }

    /** {@code "models--org--name"} to {@code "org/name"}, or null for anything else (datasets, spaces, {@code .locks}). */
    static String repoOf(String folderName) {
        if (!folderName.startsWith("models--")) return null;
        String rest = folderName.substring("models--".length());
        int sep = rest.indexOf("--");
        return sep <= 0 ? null : rest.substring(0, sep) + "/" + rest.substring(sep + 2);
    }
}
