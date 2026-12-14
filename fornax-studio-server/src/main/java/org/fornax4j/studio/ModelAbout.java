package org.fornax4j.studio;

import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * What the Models window's detail says of a model beyond what it is (fornax4j#678, fornax-studio#191): its Hugging Face
 * description ({@link ModelCards}), the person's own notes on it, and how it has been used ({@link ModelUsage}), all
 * kept in Studio's home, with no database. They are Studio's own, with a Fornax4j Server as without one: the notes and
 * usage stay in this computer's home, and the description is read with Studio's own access to the Hub.
 *
 * <p>Each is kept by the model's key ({@link #key}), so the Models list's one row for a model that chats and sees
 * ({@code chat:qwen3-vl-4b} and {@code vision:qwen3-vl-4b}) has one set of notes and one count of uses. The notes are
 * kept in the home's {@code settings.json} under {@code notes}, beside what Settings saves there ({@link MemorySetting}).
 */
final class ModelAbout {
    /** The key of the notes in {@link MemorySetting#FILE}: an object of notes, by key. */
    static final String NOTES = "notes";

    /** The longest notes saved, in characters: a page of text, and a {@code settings.json} that stays small. */
    static final int MAX_NOTES = 10_000;

    /** The roles of a catalogue set's parts, the first a set has being its main model: what its description is of. */
    private static final List<String> MAIN_ROLES = List.of("gguf", "model", "diffusion_model", "dit");

    private final Path settings;
    private final ModelCards cards;
    private final ModelUsage usage;
    private final PrintStream err;

    /**
     * @param home     Studio's home, or null where there is none (a test's server): descriptions and usage are then kept
     *                 in memory, and notes aren't saved
     * @param endpoint the Hub's address ({@link Pulls#endpoint}), or null when it isn't usable
     * @param token    the Hub token a card is read with, or null for none ({@link ModelCards})
     * @param clock    what a use's time, and a failed read's wait before the next ({@link ModelCards#RETRY_AFTER}), are
     *                 read from
     * @param err      where what is kept softly (a file that can't be read or written, a card read after a pull) is warned about
     */
    ModelAbout(Path home, URI endpoint, Supplier<String> token, Clock clock, PrintStream err) {
        this(home, endpoint, HubOffline.fromEnvironment(), token, clock, err);
    }

    /** {@code offline} in place of {@code HF_HUB_OFFLINE}'s: whether the Hub may not be asked for a card. */
    ModelAbout(Path home, URI endpoint, boolean offline, Supplier<String> token, Clock clock, PrintStream err) {
        this.settings = home == null ? null : home.resolve(MemorySetting.FILE);
        this.cards = new ModelCards(endpoint, offline, token, home == null ? null : home.resolve(ModelCards.FILE), clock, err);
        this.usage = new ModelUsage(home == null ? null : home.resolve(ModelUsage.FILE), clock, err);
        this.err = err;
    }

    /**
     * A model's key: what follows the kind in its id (after its first {@code :}), lower-cased, as the Models list groups
     * them, so {@code chat:qwen3-vl-4b} and {@code vision:qwen3-vl-4b} are one model.
     */
    static String key(String id) { return afterKind(id).toLowerCase(Locale.ROOT); }

    /**
     * What follows the kind in a model id (after its first {@code :}), stripped, its case kept: {@code org/repo/f.gguf}
     * of {@code chat:org/repo/f.gguf}, {@code ltx-2.5-distilled} of {@code video:ltx-2.5-distilled}. The one reading of
     * Studio's ids that {@link #key}, {@link #repo(String)} and {@link Anatomy} share.
     */
    static String afterKind(String id) {
        String s = id.strip();
        return s.substring(s.indexOf(':') + 1);
    }

    /**
     * The Hugging Face repo a model id is from, whose card describes it, or null where that can't be told: for a
     * catalogue id ({@code vision:qwen3-vl-4b}, {@code image:flux2-klein}, {@code chat:qwen3-0.6b}), its set's main repo
     * ({@link #repo(ModelSet)}); for a model in the cache ({@code chat:org/repo/file.gguf}) or a server's reference
     * ({@code chat:org/repo-GGUF:TAG}, {@code chat:org/repo}), {@code org/repo}.
     */
    static String repo(String id) {
        String s = id.strip(), rest = afterKind(s);
        Optional<ModelSet> set = ModelCatalog.byName(s).or(() -> ModelCatalog.byName(rest));
        if (set.isPresent()) return repo(set.get());
        String[] path = rest.split("/");
        String repo = null;
        if (path.length >= 3) repo = path[0] + "/" + path[1];
        else {
            try { repo = Pulls.reference(rest).repo(); }
            catch (IllegalArgumentException notOne) { /* neither: no repo to tell */ }
        }
        // a name the Hub could have, and no more, as the address of its card is built from it
        return repo != null && repo.matches("[\\w.-]+/[\\w.-]+") && !repo.matches("\\.+/.*|.*/\\.+") ? repo : null;
    }

    /** A catalogue set's main repo: its GGUF's, else its model's ({@link #MAIN_ROLES}), else its first part's. */
    static String repo(ModelSet set) {
        return MAIN_ROLES.stream().flatMap(role -> set.part(role).stream()).findFirst()
                .orElse(set.parts().getFirst()).primary().repo();
    }

    /**
     * {@code key}, {@code description} ({@code text}, {@code repo}, {@code url}: the repo's page; null for a card with no
     * prose, one that couldn't be read, or a model whose repo can't be told), {@code descriptionProblem} (why there is
     * none to show, in words, or null), {@code notes} ("" for none) and {@code usage} ({@link ModelUsage}; null for a
     * model not used). The description is read from the Hub when none is kept, waiting at most {@link ModelCards#TIMEOUT}.
     *
     * @throws IllegalArgumentException for no id
     */
    Map<String, Object> about(String id) {
        String key = key(required(id)), repo = repo(id);
        Map<String, Object> description = null;
        String problem;
        if (repo == null) problem = "Studio can't tell which Hugging Face repo " + id.strip() + " is from, so it has no description.";
        else {
            var d = cards.describe(repo, false);
            problem = d.problem();
            if (d.text() != null) description = Json.obj("text", d.text(), "repo", repo, "url", cards.url(repo));
        }
        return Json.obj("key", key, "description", description, "descriptionProblem", problem, "notes", notes(key),
                "usage", usage.of(key));
    }

    /**
     * Saves the notes on {@code id}'s model ({@code ""} or null removes them), keeping all else {@code settings.json}
     * holds, and answers as {@link #about} does.
     *
     * @throws IllegalArgumentException for no id, or notes longer than {@link #MAX_NOTES}
     * @throws IllegalStateException    where there is nowhere to save (no home), as {@link MemorySetting#save} refuses
     */
    Map<String, Object> saveNotes(String id, String notes) throws IOException {
        String key = key(required(id));
        if (notes != null && notes.length() > MAX_NOTES)
            throw new IllegalArgumentException("Notes can be at most " + String.format(Locale.ROOT, "%,d", MAX_NOTES)
                    + " characters; these are " + String.format(Locale.ROOT, "%,d", notes.length()) + ".");
        MemorySetting.update(settings, all -> {
            Map<String, Object> byKey = new LinkedHashMap<>();
            if (all.get(NOTES) instanceof Map<?, ?> m) m.forEach((k, v) -> { if (v instanceof String s) byKey.put(String.valueOf(k), s); });
            if (notes == null || notes.isEmpty()) byKey.remove(key);
            else byKey.put(key, notes);
            if (byKey.isEmpty()) all.remove(NOTES);
            else all.put(NOTES, byKey);
        });
        return about(id);
    }

    /** The notes kept on {@code key}, or "" for none. */
    private String notes(String key) {
        return Json.get(MemorySetting.read(settings), NOTES, key) instanceof String s ? s : "";
    }

    /**
     * Records a finished request on {@code id}'s model ({@link ModelUsage#used}): with its speeds for a chat or vision
     * reply, null for other kinds.
     */
    void used(String id, Double tokensPerSecond, Double firstTokenSeconds) {
        usage.used(key(id), tokensPerSecond, firstTokenSeconds);
    }

    /**
     * After a pull of {@code set} completes: its description is read and kept, unless it is already, off the pull's
     * thread, so the pull is neither slowed nor failed by it. It is read even where a read failed a moment ago, as the
     * Hub has just been reached; one that fails says so on {@code err}, and is tried again at a later ask.
     */
    void pulled(ModelSet set) {
        String repo = repo(set);
        if (cards.kept(repo)) return;
        Thread.ofVirtual().name("fornax-studio-card").start(() -> {
            try {
                String problem = cards.describe(repo, true).problem();
                if (problem != null) err.println("[fornax-studio] after its download, " + problem);
            } catch (RuntimeException e) {
                err.println("[fornax-studio] after its download, " + repo + "'s card couldn't be read: " + e);
            }
        });
    }

    private static String required(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("id is required");
        return id;
    }
}
