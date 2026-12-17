package org.fornax4j.hub;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * What a fine-tune of a catalogue set would be made of, before anything is downloaded ({@link FornaxHub#planFineTune}):
 * for each of its base's roles, the repo's files that could be its part, whether each fits the base's and why not, and
 * the one chosen; then the set, or why it can't be assembled. For picking a fine-tune's parts in an app (#890, #899),
 * where a refusal (several variants and none named, a part that doesn't fit) is something to show and choose from, not
 * an error. Only the Hub's file list and the files' headers are read.
 *
 * @param ref     the reference, its base by the base's id
 * @param base    the catalogue set it is a fine-tune of
 * @param commit  the commit of the repo the plan read
 * @param roles   each of the base's roles, in its order
 * @param set     the fine-tune's set, as {@link FornaxHub#fineTune} assembles it; null when refused
 * @param refusal why it can't be assembled as asked, with nothing downloaded; null when it can
 * @param license the repo's licence as its card states it ({@link RepoIndex#license(Object)}, from the file list's
 *                answer); null where it states none
 * @param gated   whether the Hub says the repo is gated (from the same answer)
 */
public record FineTunePlan(FineTuneRef ref, ModelSet base, String commit, List<RoleChoices> roles, ModelSet set,
                           Refusal refusal, String license, boolean gated) {
    /**
     * Why a set can't be assembled as asked.
     *
     * @param reason  {@link #SEVERAL_VARIANTS}, {@link #NO_VARIANT}, {@link #MISFIT} or {@link #NO_PARTS}
     * @param message in words, as {@link FornaxHub#fineTune} refuses it, listing each role's files where that helps
     * @param keep    for a {@link #MISFIT}, the roles of the pull that takes the base's part for each that doesn't fit
     *                ({@code --keep}, those kept already included): never taken unasked, since the fine-tune may have
     *                retrained that part, so results may differ from it as published; empty where there is none, or
     *                where it would leave nothing of the repo
     */
    public record Refusal(String reason, String message, List<String> keep) {
        /** A role has several files, and no variant was named or the one named doesn't settle it. */
        public static final String SEVERAL_VARIANTS = "SEVERAL_VARIANTS";
        /** No part of the repo is of the variant named. */
        public static final String NO_VARIANT = "NO_VARIANT";
        /** A file doesn't fit in place of the base's part: its header has another shape. */
        public static final String MISFIT = "MISFIT";
        /** The repo has no file that can be a part of the base. */
        public static final String NO_PARTS = "NO_PARTS";

        public Refusal {
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(message, "message");
            keep = keep == null ? List.of() : List.copyOf(keep);
        }

        public Refusal(String reason, String message) { this(reason, message, List.of()); }
    }

    /**
     * One of the repo's files that could be a role's part.
     *
     * @param sizeBytes its size as the Hub lists it; null where it doesn't say
     * @param precision what its name says ({@link PartFacts#named}); null for none
     * @param fits      whether its header fits the base's part; null where it wasn't read (a plan that stopped at a
     *                  refusal before reading it)
     * @param why       why it doesn't fit, in words; null when it does, or wasn't read
     * @param variant   the variant that chooses it: planned again with it ({@link FineTuneRef#withVariant}), its role's
     *                  {@link RoleChoices#chosen} is this file (unless the role is kept). Its name's precision word ({@code q8_0},
     *                  {@code fp8_e4m3fn}); null where its name has none, or the word names another of its role's files
     *                  too ({@code fp8} in {@code x-fp8.safetensors} is in {@code x-fp8_e4m3fn.safetensors} as well), or
     *                  it fits none of the roles it could be
     */
    public record Choice(String repo, String file, Long sizeBytes, String precision, Boolean fits, String why, String variant) {}

    /**
     * A role's candidates in the repo, and the file chosen for it.
     *
     * @param chosen the file the plan takes for the role; null where the base's part is taken (the repo has none, or the
     *               role is kept) or none could be chosen (several, and the variant doesn't settle which)
     * @param kept   whether the role was asked to keep the base's part ({@code --keep})
     */
    public record RoleChoices(String role, List<Choice> choices, String chosen, boolean kept) {
        public RoleChoices { choices = List.copyOf(choices); }
    }

    public FineTunePlan { roles = List.copyOf(roles); }

    /**
     * The fine-tune's title, as its set has it ({@code "LTX-2.5 22B distilled, owner/repo Q8_0 (fine-tune)"}), refused
     * or not.
     */
    public String title() {
        if (set != null) return set.title();
        return FineTunes.title(base, new ModelSet.FineTune(base.id(), ref.repo(), ref.revision(), commit, ref.variant(),
                roles.stream().filter(RoleChoices::kept).map(RoleChoices::role).toList()));
    }

    /**
     * The reference that pulls what this plan chose, pinned to the commit it read
     * ({@code ltx-2.5-distilled+acme/Tune@<commit>:q8_0}), to send with {@link #keep()}; null when refused.
     */
    public FineTuneRef reference() {
        return refusal != null ? null : new FineTuneRef(ref.base(), ref.repo(), commit, ref.variant());
    }

    /** The roles kept from the base, to send with {@link #reference()}; null when refused. */
    public List<String> keep() {
        return refusal != null ? null : roles.stream().filter(RoleChoices::kept).map(RoleChoices::role).toList();
    }

    /** The choices for one role. */
    public Optional<RoleChoices> role(String role) { return roles.stream().filter(r -> r.role().equals(role)).findFirst(); }
}
