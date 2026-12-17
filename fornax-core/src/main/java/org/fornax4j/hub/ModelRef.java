package org.fornax4j.hub;

import org.fornax4j.hub.HubException.Reason;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A model on the Hugging Face Hub by name: {@code owner/repo[@revision][:tag]}, the form {@code fornax pull} takes and
 * {@link FornaxHub#fetch} downloads. The tag picks a file in the repo: a quant such as {@code Q4_K_M} (matched against
 * the repo's GGUF file names, ignoring case), or a file's name or path. With no tag, the repo must hold exactly one
 * GGUF model. A split GGUF ({@code -00001-of-00003.gguf}) brings all its parts.
 *
 * <pre>{@code
 * unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M
 * Qwen/Qwen3-0.6B-GGUF                          (its only GGUF model)
 * ggerganov/whisper.cpp:ggml-base.en.bin        (a file by name)
 * some/repo@v1.2:Q8_0                           (a branch, tag or commit; default main)
 * }</pre>
 *
 * A URL isn't a reference: {@link #parse} refuses one and says which reference to use instead.
 *
 * @param revision null for the default branch ({@code main})
 * @param tag      null to take the repo's only GGUF model
 */
public record ModelRef(String repo, String revision, String tag) {
    private static final Pattern REF = Pattern.compile("([\\w.-]+/[\\w.-]+)(?:@([^:@\\s]+))?(?::([^:\\s]+))?");
    private static final Pattern HF_URL = Pattern.compile(
            "https?://(?:www\\.)?(?:huggingface\\.co|hf\\.co)/(?:models/)?([\\w.-]+/[\\w.-]+)(?:/(?:blob|resolve|tree)/([^/?#]+)(?:/([^?#]+))?)?/?(?:[?#].*)?");

    public ModelRef {
        Objects.requireNonNull(repo, "repo");
        if (revision != null && revision.isBlank()) revision = null;
        if (tag != null && tag.isBlank()) tag = null;
    }

    /** {@code owner/repo[@revision][:tag]}, or an IllegalArgumentException saying what a reference looks like. */
    public static ModelRef parse(String s) {
        return tryParse(s).orElseThrow(() -> new IllegalArgumentException(urlHint(s).map(ref ->
                        "a URL isn't a model reference: use " + ref + " (owner/repo[@revision][:tag])")
                .orElse("not a model reference: " + s + " (owner/repo[@revision][:tag], e.g. "
                        + "unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M)")));
    }

    /** The reference s spells, or empty when it isn't one (a URL, a path with more than one '/', ...). */
    public static Optional<ModelRef> tryParse(String s) {
        if (s == null) return Optional.empty();
        Matcher m = REF.matcher(s.strip());
        return m.matches() ? Optional.of(new ModelRef(m.group(1), m.group(2), m.group(3))) : Optional.empty();
    }

    /**
     * Whether s, which names no existing file, reads as a reference rather than a mistyped path: it matches the
     * grammar, and isn't {@code folder/model.gguf} (a relative path with a model file's extension and no tag).
     */
    static boolean looksLikeReference(String s) {
        Optional<ModelRef> r = tryParse(s);
        if (r.isEmpty()) return false;
        String lower = r.get().repo.toLowerCase(Locale.ROOT);
        boolean fileLike = lower.endsWith(".gguf") || lower.endsWith(".bin") || lower.endsWith(".safetensors");
        return !(fileLike && r.get().tag == null && r.get().revision == null);
    }

    /** For a Hugging Face URL, the reference that names the same file (or repo), as the error for a URL suggests. */
    public static Optional<String> urlHint(String s) {
        if (s == null) return Optional.empty();
        Matcher m = HF_URL.matcher(s.strip());
        if (!m.matches()) return Optional.empty();
        String rev = m.group(2), file = m.group(3);
        return Optional.of(new ModelRef(m.group(1), "main".equals(rev) ? null : rev, file).toString());
    }

    /**
     * The files of this reference's model among a repo's paths, the one to load first: a tag that is a file's path or
     * name takes that file (a split GGUF with its other parts, an mmproj on its own); otherwise the GGUF model the tag
     * picks, or with no tag the repo's only one. What {@link FornaxHub#fetch} downloads and {@code fornax pull owner/repo:TAG} selects.
     *
     * @throws HubException ({@link HubException.Reason#NOT_FOUND}) when nothing matches
     * @throws IllegalArgumentException when several models match, naming them
     */
    public List<String> pick(java.util.Collection<String> paths) throws HubException { return pick(paths, true); }

    /**
     * {@link #pick(java.util.Collection)}; strict false gives empty instead of failing on no match or several, for the
     * cache, where a model that isn't there yet is the usual case.
     */
    List<String> pick(java.util.Collection<String> paths, boolean strict) throws HubException {
        Map<String, List<String>> models = GgufFiles.models(paths);
        if (tag != null && (!GgufFiles.isGguf(tag) || GgufFiles.isAuxiliary(tag))) {   // a file by name: models() skips mmproj
            List<String> named = paths.stream().filter(p -> p.equals(tag) || GgufFiles.name(p).equals(tag)).toList();
            if (named.size() == 1) return named;
            if (named.size() > 1) {
                if (!strict) return List.of();
                throw new IllegalArgumentException(tag + " is ambiguous in " + repo + ":\n  " + lines(named));
            }
        }
        List<String> hits = tag == null ? List.copyOf(models.keySet()) : GgufFiles.match(models, tag);
        if (hits.size() == 1) return GgufFiles.allParts(models.get(hits.get(0)));
        if (!strict) return List.of();
        if (hits.isEmpty()) throw new HubException(Reason.NOT_FOUND, repo, (tag == null
                ? repo + " has no GGUF model" : "No file or GGUF model matching " + tag + " in " + repo)
                + (models.isEmpty() ? "; name a file: " + repo + ":FILE." : ". It has:\n  " + lines(models.keySet())));
        throw new IllegalArgumentException((tag == null ? repo + " has several GGUF models" : tag + " matches several models in "
                + repo) + "; name one:\n  " + lines(hits.stream().map(h -> repo + ":" + h).toList()));
    }

    /**
     * The models the tag matches in {@code paths} when it matches several and each is a part of a ComfyUI model set
     * ({@link ModelFolders#setFolder}), such as a fine-tune's diffusion model and text encoder of one precision; else
     * empty. Those are refused as a set's parts ({@link FornaxHub#refuseSetParts}), which says what runs them, rather
     * than as several to choose from, none of which runs alone (#898).
     */
    public List<String> setPartsMatched(java.util.Collection<String> paths) {
        if (tag == null) return List.of();
        List<String> hits = GgufFiles.match(GgufFiles.models(paths), tag);
        return hits.size() > 1 && hits.stream().allMatch(h -> ModelFolders.setFolder(h).isPresent()) ? hits : List.of();
    }

    /** A line each, whatever the names: the cache may hold one with a line break, which {@link RepoIndex} leaves out. */
    private static String lines(java.util.Collection<String> names) {
        return String.join("\n  ", names.stream().map(n -> RepoIndex.CONTROL.matcher(n).replaceAll("?")).toList());
    }

    /** Whether its revision is a branch or tag ({@code @main}), not a commit: whose file only the Hub can name. */
    public boolean onBranch() { return revision != null && !CacheLayout.isCommit(revision); }

    @Override public String toString() {
        return repo + (revision == null ? "" : "@" + revision) + (tag == null ? "" : ":" + tag);
    }
}
