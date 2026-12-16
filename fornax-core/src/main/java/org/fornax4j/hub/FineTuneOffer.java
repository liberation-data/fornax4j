package org.fornax4j.hub;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.fornax4j.MemoryCheck;

/**
 * The variants a fine-tune can be pulled in, for a person to choose from before anything is downloaded
 * ({@link FornaxHub#offerFineTune}): one option for each variant of the part that makes the fine-tune (its diffusion
 * model, the first of its base's parts), each with what the whole set would take, whether it fits this machine, and
 * whether it is downloaded already; and the one to recommend, the largest that fits. A plan that needs no choice (a
 * variant named, or one file only) has one option; one refused for another reason has none.
 *
 * <p>Before the download is asked, an app shows its {@link #notes}: the licences to check, and what a community
 * fine-tune of its kind may do that its base wouldn't. They are information, not a question to accept.
 *
 * @param plan        the fine-tune's plan as asked ({@link FornaxHub#planFineTune})
 * @param role        the part whose variants the options are; null where there is no choice to make
 * @param options     one for each variant, in the order the repo lists its files
 * @param baseLicense the base's licence: the catalogue's word for it, else as its diffusion model's repo's card states
 *                    it; null where it states none, or {@link #UNREAD} where the card couldn't be read
 */
public record FineTuneOffer(FineTunePlan plan, String role, List<Option> options, String baseLicense) {

    /** {@link #baseLicense} where the base's card couldn't be read (offline, say). */
    public static final String UNREAD = "couldn't be read here";

    /** How an option stands on this machine. */
    public enum Mark {
        /** It loads and fits. */
        FITS,
        /** It loads and fits, with little room left for anything else. */
        LITTLE_ROOM,
        /** It can't be run here: its part doesn't load for this model, or it is too large for this machine. */
        NO
    }

    /**
     * One variant.
     *
     * @param variant   the word that chooses it ({@code q8_0}); null for a plan that names none and needs none
     * @param plan      the fine-tune's plan with it
     * @param pull      what pulling it would download, with the sizes; null where its plan is refused
     * @param setBytes  what the whole set takes on disk, its base's parts included; 0 where its plan is refused
     * @param fit       whether the set and its working memory fit this machine now
     */
    public record Option(String variant, FineTunePlan plan, PullPlan pull, long setBytes, MemoryCheck.Fit fit) {
        public Option {
            Objects.requireNonNull(plan, "plan");
            Objects.requireNonNull(fit, "fit");
        }

        /** The size of the part this option chooses, as the Hub lists it; null where it doesn't say. */
        public Long partBytes(String role) {
            return plan.role(role).flatMap(r -> r.choices().stream().filter(c -> c.file().equals(r.chosen())).findFirst())
                    .map(FineTunePlan.Choice::sizeBytes).orElse(null);
        }

        /**
         * The pull that takes the base's part in place of each of this variant's own that doesn't load for this model
         * (its text encoder, a VAE): {@code fornax pull <reference> --keep llm}, those kept already included. Only ever
         * offered, never taken unasked: the fine-tune may have retrained that part, so results may differ from it as
         * published ({@link FineTunes#MAY_DIFFER}). Null where this variant isn't refused so, where its own diffusion
         * model doesn't load (taking the base's would be no fine-tune), or where it would leave nothing of the repo.
         */
        public String keepInstead() {
            var r = plan.refusal();
            if (r == null || !FineTunePlan.Refusal.MISFIT.equals(r.reason()) || r.keep().isEmpty()
                    || r.keep().contains(plan.base().parts().get(0).role())) return null;
            return "fornax pull " + plan.ref() + " --keep " + String.join(",", r.keep());
        }

        /** The parts {@link #keepInstead} takes the base's for, in words: "text encoder", "text encoder and VAE". */
        public String keptInsteadWords() {
            if (keepInstead() == null) return null;
            var kept = plan.roles().stream().filter(FineTunePlan.RoleChoices::kept).map(FineTunePlan.RoleChoices::role).toList();
            return String.join(" and ", plan.refusal().keep().stream().filter(k -> !kept.contains(k)).map(FineTunes::roleNoun).toList());
        }

        /** Whether everything it needs is on disk already. */
        public boolean downloaded() { return pull != null && pull.complete(); }

        /** How it stands here: refused, or not fitting now or ever, is {@link Mark#NO}; a fit not known counts as fitting. */
        public Mark mark() {
            if (plan.refusal() != null || fit == MemoryCheck.Fit.TOO_LARGE || fit == MemoryCheck.Fit.NOT_NOW) return Mark.NO;
            return fit == MemoryCheck.Fit.LITTLE_ROOM ? Mark.LITTLE_ROOM : Mark.FITS;
        }

        /**
         * Why it is marked so, in a few words ("its diffusion model doesn't fit this model", "fits, little room left");
         * null for a variant that simply fits.
         */
        public String why() {
            if (plan.refusal() != null) return refusedWhy(plan.refusal().message());
            return switch (fit) {
                case TOO_LARGE -> "more than this machine has for it";
                case NOT_NOW -> "more than is free now";
                case LITTLE_ROOM -> "fits, little room left";
                case UNKNOWN -> "free memory not known here";
                case FITS -> null;
            };
        }
    }

    public FineTuneOffer {
        Objects.requireNonNull(plan, "plan");
        options = List.copyOf(options);
    }

    /**
     * The notes to show with the plan, before the download is asked, each a line of its own: the licences to check
     * ({@link #licenseNote}), then what a community fine-tune of the base's kind may do ({@link #riskNote}), where
     * there is a word for its kind. Neutral: they say what any fine-tune may do, never what this one does.
     */
    public List<String> notes() {
        String risk = riskNote(plan.base().kind());
        return risk == null ? List.of(licenseNote()) : List.of(licenseNote(), risk);
    }

    /**
     * The licences to check, the fine-tune's card's beside its base's: "Check the licence: ... some-org/repo: not
     * stated; Lightricks/LTX-2.5 (its base): ...".
     */
    public String licenseNote() {
        return "Check the licence: a fine-tune can carry different terms from its base (for example, no commercial use). "
                + plan.ref().repo() + ": " + stated(plan.license()) + "; "
                + plan.base().parts().get(0).primary().repo() + " (its base): " + stated(baseLicense) + ".";
    }

    private static String stated(String license) { return license == null || license.isBlank() ? "not stated" : license; }

    /**
     * What a community fine-tune of a kind may do that the original wouldn't, in a line: a language model may follow
     * instructions hidden in what it reads; a model that makes images, video or sound may make what the original
     * wouldn't. Null for the other kinds (an embedding model, a detector), which neither says.
     */
    public static String riskNote(ModelSet.Kind kind) {
        return switch (kind) {
            case CHAT, VISION -> "Community fine-tunes can follow instructions hidden in web pages, files or tool output more "
                    + "readily than the original. If it uses tools, keep its permissions narrow.";
            case IMAGE, VIDEO, SONG, SPEECH -> "Community fine-tunes can make content the original wouldn't.";
            default -> null;
        };
    }

    /** Whether there is a choice to make: several variants, none named. */
    public boolean asks() { return options.size() > 1; }

    /**
     * The option to take when none is named: the largest set that fits, else the largest that fits with little room;
     * empty where none can be run here.
     */
    public Optional<Option> recommended() {
        Comparator<Option> larger = Comparator.comparingLong(Option::setBytes);
        return options.stream().filter(o -> o.mark() == Mark.FITS).max(larger)
                .or(() -> options.stream().filter(o -> o.mark() == Mark.LITTLE_ROOM).max(larger));
    }

    /** The option of a variant, in any case, as a reference takes it ({@code Q8_0} is {@code q8_0}). */
    public Optional<Option> option(String variant) {
        return options.stream().filter(o -> o.variant() == null ? variant == null : o.variant().equalsIgnoreCase(variant)).findFirst();
    }

    /**
     * A refusal in a few words, for a list: a part that doesn't fit, by its role ("its text encoder doesn't fit this model");
     * else the refusal's first line. (A file that fits none of its roles refuses the whole offer, never one option.)
     */
    private static String refusedWhy(String message) {
        var misfit = java.util.regex.Pattern.compile(" doesn't fit in place of [^']+'s ([a-z_]+)\\.").matcher(message);
        if (misfit.find()) return "its " + FineTunes.roleNoun(misfit.group(1)) + " doesn't fit this model";
        int nl = message.indexOf('\n');
        return nl < 0 ? message : message.substring(0, nl);
    }
}
