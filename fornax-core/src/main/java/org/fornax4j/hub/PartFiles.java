package org.fornax4j.hub;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.fornax4j.hub.RepoIndex.RepoFile;

/**
 * One part's files in a fine-tune's repo, as a table: a row for each file, with the precision its name says
 * ({@link Variants#of}) and, read when needed, whether its header fits the base's part. Every choice a plan makes for
 * the part, and every refusal and command it suggests, is read from this table and from nothing else (#898), so that
 * each command a refusal suggests either resolves the part or is refused for that part again:
 * <ul>
 *   <li>a variant picks the rows of its precision ({@link #matching}): exactly, so {@code fp8} isn't
 *       {@code fp8_scaled}; by a word of the name only where no row's precision is it;</li>
 *   <li>one row left: it is the part ({@link Decision.Kind#CHOSEN});</li>
 *   <li>rows in several precisions: a variant settles it, so the plan asks for one, listing them
 *       ({@link Decision.Kind#ASK_VARIANT});</li>
 *   <li>rows in one precision (a spatial and a temporal upscaler, both bf16): no variant settles it, so their headers
 *       do: the one that fits the base's part is taken; where none does, the part doesn't fit
 *       ({@link Decision.Kind#NONE_FITS}); where several do, the plan names them and offers the base's part instead
 *       ({@link Decision.Kind#UNTELLABLE}).</li>
 * </ul>
 */
final class PartFiles {

    /** The most rows whose headers are read to tell them apart: a part is in a few files of one precision. */
    static final int MAX_FITTING = 8;

    /** Whether a row's file fits the base's part: "" when it does, else why not. Read once a file. */
    @FunctionalInterface
    interface Fit {
        String why(RepoFile f) throws IOException;
    }

    /**
     * What the table settles for the part.
     *
     * @param kind  what it settles
     * @param files the file chosen ({@link Kind#CHOSEN}), the files a variant would choose among
     *              ({@link Kind#ASK_VARIANT}), those of one precision that fit ({@link Kind#UNTELLABLE}), or those that
     *              don't ({@link Kind#NONE_FITS})
     * @param why   for {@link Kind#NONE_FITS}, why the first doesn't fit; else null
     */
    record Decision(Kind kind, List<RepoFile> files, String why) {
        enum Kind { CHOSEN, ASK_VARIANT, UNTELLABLE, NONE_FITS }

        Decision {
            Objects.requireNonNull(kind, "kind");
            files = List.copyOf(files);
        }
    }

    private final String role;
    private final List<RepoFile> rows;

    PartFiles(String role, List<RepoFile> rows) {
        this.role = Objects.requireNonNull(role, "role");
        this.rows = List.copyOf(rows);
    }

    String role() { return role; }

    List<RepoFile> rows() { return rows; }

    /** A row's precision, in lower case; null where its name says none. */
    static String precision(RepoFile f) { return Variants.of(f.path()).map(p -> p.toLowerCase(Locale.ROOT)).orElse(null); }

    /**
     * The rows a variant picks: those whose precision it is; where none's is, those with it as a word of their name
     * ({@link Variants#has}); none where neither.
     */
    List<RepoFile> matching(String variant) {
        String v = variant.toLowerCase(Locale.ROOT);
        List<RepoFile> exact = rows.stream().filter(f -> v.equals(precision(f))).toList();
        return !exact.isEmpty() ? exact : rows.stream().filter(f -> Variants.has(f.path(), variant)).toList();
    }

    /**
     * The variant that picks {@code f} alone: its precision, where no other row has the same; null for none (no
     * precision, or one it shares).
     */
    String variant(RepoFile f) {
        if (!rows.contains(f)) return null;
        String p = precision(f);
        if (p == null) return null;
        return rows.stream().filter(g -> p.equals(precision(g))).count() == 1 ? p : null;
    }

    /** The distinct precisions of the rows, in their order; a row of none isn't counted. */
    Set<String> precisions(List<RepoFile> files) {
        Set<String> out = new LinkedHashSet<>();
        for (RepoFile f : files) {
            String p = precision(f);
            if (p != null) out.add(p);
        }
        return out;
    }

    /** Whether a variant tells {@code files} apart: they are in several precisions, or some in one and some in none. */
    boolean asks(List<RepoFile> files) {
        int n = precisions(files).size();
        return n > 1 || n == 1 && files.stream().anyMatch(f -> precision(f) == null);
    }

    /**
     * What the table settles with {@code variant} named (null for none): the rows it picks, or every row where it picks
     * none of this part's (a variant may name another part's precision only), then as the class says. Headers are read
     * through {@code fit} only where rows of one precision are left, and at most {@link #MAX_FITTING} of them.
     */
    Decision decide(String variant, Fit fit) throws IOException {
        List<RepoFile> picked = variant == null ? rows : matching(variant);
        if (picked.isEmpty()) picked = rows;
        if (picked.size() == 1) return new Decision(Decision.Kind.CHOSEN, picked, null);
        if (asks(picked)) return new Decision(Decision.Kind.ASK_VARIANT, picked, null);
        if (picked.size() > MAX_FITTING) return new Decision(Decision.Kind.UNTELLABLE, picked, null);
        List<RepoFile> fits = new ArrayList<>();
        String firstWhy = null;
        for (RepoFile f : picked) {
            String why = fit.why(f);
            if (why.isEmpty()) fits.add(f);
            else if (firstWhy == null) firstWhy = why;
        }
        if (fits.size() == 1) return new Decision(Decision.Kind.CHOSEN, fits, null);
        if (fits.isEmpty()) return new Decision(Decision.Kind.NONE_FITS, picked, firstWhy);
        return new Decision(Decision.Kind.UNTELLABLE, fits, null);
    }
}
