package org.fornax4j.hub;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A community fine-tune of a catalogue set by name: {@code <base>+<owner>/<repo>[@revision][:variant]}, such as
 * {@code ltx-2.5-distilled+acme/Tune:q8_0}. The base is a catalogue set's id or alias, the repo the Hugging Face repo
 * that ships the fine-tune's parts, the revision a branch, tag or commit (default {@code main}), and the variant the
 * precision to take where the repo has several of a part ({@code q8_0}, {@code q4_k_m}, {@code fp8}, {@code int8},
 * {@code bf16}), matched in file names ignoring case. One string, so that it names the set wherever a catalogue alias
 * does: {@link FornaxHub#fetch}, {@code fornax pull}, a command's or a server's model. {@link FineTunes} assembles and
 * keeps the set.
 *
 * <p>An optional group's set ({@code flux3-klein+pup}, {@link ModelSet#group}) isn't one: what follows its {@code +}
 * names no repo.
 *
 * @param base     the base set as written; {@link #toString} writes its id once it is known ({@link #withBase})
 * @param revision null for the default branch
 * @param variant  in lower case; null for none
 */
public record FineTuneRef(String base, String repo, String revision, String variant) {
    private static final Pattern REF = Pattern.compile("([^+\\s]+)\\+([\\w.-]+/[\\w.-]+)(?:@([^:@\\s]+))?(?::([\\w.-]+))?");

    public FineTuneRef {
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(repo, "repo");
        if (revision != null && revision.isBlank()) revision = null;
        variant = variant == null || variant.isBlank() ? null : variant.toLowerCase(Locale.ROOT);
        // a repo's name names folders and a revision a ref, as ModelSet.Source checks them; a revision is printed, so
        // no control character (a hand-edited manifest's, FineTunes)
        if (revision != null && RepoIndex.CONTROL.matcher(revision).find()) throw new IllegalArgumentException("not a revision: " + revision);
        new ModelSet.Source(repo, "x", revision == null ? "main" : revision);
    }

    /** The reference s spells, or empty when it isn't one (a catalogue alias, an optional group's set, an org/name reference). */
    public static Optional<FineTuneRef> tryParse(String s) {
        if (s == null) return Optional.empty();
        Matcher m = REF.matcher(s.strip());
        if (!m.matches()) return Optional.empty();
        try { return Optional.of(new FineTuneRef(m.group(1), m.group(2), m.group(3), m.group(4))); }
        catch (IllegalArgumentException e) { return Optional.empty(); }   // a repo of . or .., a revision with ..
    }

    /** {@code <base>+<owner>/<repo>[@revision][:variant]}, or an IllegalArgumentException saying what one looks like. */
    public static FineTuneRef parse(String s) {
        return tryParse(s).orElseThrow(() -> new IllegalArgumentException("not a fine-tune reference: " + s
                + " (<base set>+<owner>/<repo>[@revision][:variant], e.g. ltx-2.5-distilled+owner/repo:q8_0)"));
    }

    /** Whether s reads as a fine-tune reference, from the name alone. */
    public static boolean looksLike(String s) { return tryParse(s).isPresent(); }

    /** This reference with its base as the base set's id, so that an alias and the id name the same set. */
    public FineTuneRef withBase(String id) { return new FineTuneRef(id, repo, revision, variant); }

    /** This reference with another variant (null for none). */
    public FineTuneRef withVariant(String variant) { return new FineTuneRef(base, repo, revision, variant); }

    @Override public String toString() {
        return base + "+" + repo + (revision == null ? "" : "@" + revision) + (variant == null ? "" : ":" + variant);
    }
}
