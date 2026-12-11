package org.liberationdata.fornax.studio;

import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.hub.GgufFiles;
import org.liberationdata.fornax.hub.GgufHeader;
import org.liberationdata.fornax.hub.HubException;
import org.liberationdata.fornax.hub.ModelCard;
import org.liberationdata.fornax.hub.ModelKinds;
import org.liberationdata.fornax.hub.ModelRef;
import org.liberationdata.fornax.hub.RepoIndex;
import org.liberationdata.fornax.hub.TextEncoders;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

/**
 * What the Hub says of a model named by reference, before anything is downloaded (fornax-studio#87): the files the
 * reference picks and their size, read with the Hub's file list ({@link RepoIndex}, with the token a download would
 * use), and from the repo's card the licence as it states it, whether the repo is gated, and the architecture of its
 * GGUF. Studio shows this before a person accepts the licence and downloads.
 *
 * <p>The card is read without a token, and no redirect is followed: a gated repo's card is public, and nothing the
 * person gave goes anywhere but the Hub's file list, and the start of the model's GGUF, which the Hub's own address is
 * asked for with the token a download would send, and the CDN it redirects to without it ({@link RepoIndex}). A card that can't be read leaves the licence not stated, never
 * guessed. A repo with no GGUF is refused ({@link #NOT_GGUF}): Studio runs GGUF models, so it would download nothing it
 * could run, and so is one whose card names an architecture llama.cpp doesn't run ({@link #ARCHITECTURE}), and one
 * whose GGUF's header says it is an encoder for another model to use ({@link #ENCODER}): a text encoder that image and
 * video models use is no model to run on its own, however llama.cpp would load it.
 */
final class Lookups {
    /** The reason a repo without a GGUF model is refused with. */
    static final String NOT_GGUF = "NOT_GGUF";
    /** The reason a model whose card names an architecture the engine doesn't run is refused with. */
    static final String ARCHITECTURE = "ARCHITECTURE";
    /**
     * The reason a GGUF that is an encoder for another model to use (a text encoder that image and video models use) is
     * refused with: it has nothing to run on its own ({@link LocalModels#encoder}); and an embedding or reranking
     * model's encoder whose GGUF sets no pooling type, which llama.cpp pools nothing with
     * ({@link LocalModels#unpooled}).
     */
    static final String ENCODER = "ENCODER";

    /** The reason a token the Hub refused for a public, ungated repo is reported with: the token is at fault, not the repo. */
    static final String TOKEN_REFUSED = "TOKEN_REFUSED";

    /** The architectures llama.cpp runs at the pinned commit ({@code llama-architectures.txt}, which says how it's made). */
    static final Set<String> ARCHITECTURES = architectures();

    /** How long the card's request may take. */
    private static final Duration CARD_TIMEOUT = Duration.ofSeconds(20);

    /**
     * The most of a card Studio reads: 512 KiB. A card as the Hub's API gives it is tens of KB (a GGUF repo of every
     * quantization, shards included, is under 25 KB), so this is far more than any real one needs, while a Hub that
     * sends a huge or endless body costs this much memory at most. The read stops one byte past it, and a card that
     * long is unreadable, never parsed cut short: the lookup states no licence and says why ({@code cardUnreadable}),
     * and a token refusal stands as the Hub gave it ({@link #tokenRefused}).
     */
    static final int MAX_CARD_BYTES = 512 << 10;

    private final URI endpoint;
    /** Whether the Hub isn't to be asked ({@link HubOffline}): a lookup is then refused, as a download of what isn't on disk is. */
    private final boolean offline;
    /** The Hub's file list for a token (or none). */
    private final BiFunction<URI, String, RepoIndex> indexes;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10)).build();

    /** {@code endpoint}: the Hub's address, as {@link Pulls#endpoint} has it (null when it isn't usable). */
    Lookups(URI endpoint) { this(endpoint, HubOffline.fromEnvironment(), RepoIndex::new); }

    /** A test's: the Hub asked, whatever the environment says, through {@code indexes}. */
    Lookups(URI endpoint, BiFunction<URI, String, RepoIndex> indexes) { this(endpoint, false, indexes); }

    /** {@code offline} in place of {@code HF_HUB_OFFLINE}'s. */
    Lookups(URI endpoint, boolean offline, BiFunction<URI, String, RepoIndex> indexes) {
        this.endpoint = endpoint;
        this.offline = offline;
        this.indexes = indexes;
    }

    /** A reference the Hub has, but that Studio refuses to get, with its {@link #reason}: a 422 the page shows. */
    static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        final String reason;

        Refused(String reason, String message) {
            super(message);
            this.reason = reason;
        }
    }

    /**
     * The Hub's refusal of the token sent, for a repo that needs none ({@link #TOKEN_REFUSED}): the token is mistyped,
     * expired or revoked, and is to be replaced or forgotten. The Hub answers such a token with a 401 even for a public
     * repo, which, said as it comes, reads as a gated one (fornax4j#490).
     */
    static final class TokenRefused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        TokenRefused(String repo, URI endpoint, TokenFrom from) {
            super("Hugging Face refused " + (from == TokenFrom.STUDIO ? "the token Fornax4j Studio keeps"
                    : "the token from HF_TOKEN (or HUGGING_FACE_HUB_TOKEN) or your hf login") + ", sent for " + repo + ". "
                    + repo + " is public and not gated, so it needs no token: the token itself was refused (mistyped,"
                    + " expired, revoked, or without read access)."
                    + " Replace it with a read token from " + endpoint + "/settings/tokens, or "
                    + (from == TokenFrom.STUDIO ? "forget it." : "remove it (unset HF_TOKEN or HUGGING_FACE_HUB_TOKEN, or run"
                    + " `hf auth logout`)."));
        }
    }

    /** Where the token a request sent the Hub came from, which is where it is replaced or removed. */
    enum TokenFrom {
        /** The request's own, or the one the desktop app gave from its keychain: forgotten in Studio. */
        STUDIO,
        /**
         * {@code HF_TOKEN} (or {@code HUGGING_FACE_HUB_TOKEN}), or the token file {@code hf auth login} writes: unset, or
         * logged out of.
         */
        ENVIRONMENT
    }

    /**
     * The reference's files, size, licence, gated and architecture, or those of the pinned reference of an embedding
     * model or reranker a server knows by a short name ({@code bge-m3}, {@link ServerDownloads#knownByName}, #598):
     * {@code id} (the reference as written, that pinned one for a short name), {@code repo},
     * {@code revision}, {@code commit}, {@code files} ({@code path}, {@code size}), {@code bytesTotal} (-1 when the Hub
     * didn't give a size), {@code cardUrl}, {@code license} (the card's {@code license}, or for {@code other} its
     * {@code license_name}; null when the card doesn't state one), {@code licenseLink} ({@link #licenseLink}), {@code gated} and
     * {@code architecture} (null when not stated); from the start of the model's GGUF ({@link #header}), {@code kind}
     * (what a Fornax4j Server's {@code /v1/models} will say of it once downloaded, worked out by the same code,
     * {@link LocalModels#kind}: {@code chat}, {@code embedding}, {@code rerank}, ...) and {@code poolingType} (its
     * {@code <arch>.pooling_type}: {@code none}, {@code mean}, {@code cls}, {@code last} or {@code rank}; null when the
     * header has none), both null when the header can't be read; {@code textEncoderFor}, the image presets a model whose
     * card says it is a text encoder is for ({@link #textEncoderFor}; null for any other); and {@code cardUnreadable}: why the card couldn't be
     * read, in words (too large, over {@link #MAX_CARD_BYTES}, included), or null when it was.
     *
     * @throws IllegalArgumentException for a name that isn't a reference, or a tag that matches several models (naming
     *                                  them; unless they are all encoders, {@link #ENCODER}), or with an unusable Hub
     *                                  address
     * @throws HubException             {@code OFFLINE} under {@code HF_HUB_OFFLINE}, the Hub not asked; or as the Hub
     *                                  refuses the file list: {@code NOT_FOUND}, {@code ACCESS_DENIED}, ...
     * @throws TokenRefused             when the Hub refuses the token for a repo whose public card says it isn't gated
     * @throws Refused                  for a repo without a GGUF model ({@link #NOT_GGUF}), a card naming an
     *                                  architecture llama.cpp doesn't run ({@link #ARCHITECTURE}), or a GGUF whose header
     *                                  says it is an encoder for another model to use ({@link #ENCODER}), or a repo
     *                                  of several GGUFs, or a tag matching several, that are all encoders
     *                                  ({@link #encoders})
     */
    Map<String, Object> lookup(String name, String token) throws IOException {
        ModelRef ref = reference(name);
        if (offline) throw new HubException(HubException.Reason.OFFLINE, ref.repo(), ref.repo() + " can't be looked up:"
                + " HF_HUB_OFFLINE is set, so Studio doesn't ask Hugging Face. Unset it to look a model up, or run one"
                + " already downloaded.");
        if (endpoint == null) throw new IllegalArgumentException("the Hub's address (HF_ENDPOINT) isn't usable");
        RepoIndex index = indexes.apply(endpoint, token);
        RepoIndex.RepoInfo info;
        try { info = index.info(ref.repo(), ref.revision() == null ? "main" : ref.revision()); }
        catch (HubException e) {
            // The Hub answers a name it has no public repo for as it does a gated one (401). A gated repo's card is
            // public, so one that can't be read either is no model anybody can get here: it is said as not found.
            if (e.reason() != HubException.Reason.ACCESS_DENIED) throw e;
            Card card = card(ref);
            // token is the checked one (Pulls.checked): null for none or a blank one, so null is "no token sent"
            if (token != null && ungated(card.json())) throw new TokenRefused(ref.repo(), endpoint, TokenFrom.STUDIO);
            // a card too large to read is still one the Hub has: the refusal stands, as for a readable card
            if (card.json() != null || card.tooLarge()) throw e;
            throw new HubException(HubException.Reason.NOT_FOUND, ref.repo(), ref.repo() + ": Hugging Face has no public model by"
                    + " that name (names are case-sensitive). A private one needs a token that can read it.");
        }
        List<String> paths = info.files().stream().map(RepoIndex.RepoFile::path).toList();
        if (GgufFiles.models(paths).isEmpty())
            throw new Refused(NOT_GGUF, ref.repo() + " has no GGUF model: Studio runs GGUF models, so there is nothing in it to get.");
        List<Object> files = new ArrayList<>();
        long total = 0;
        List<String> picked;
        try { picked = ref.pick(paths); }
        catch (IllegalArgumentException several) {
            // several to choose from, but none worth choosing when they are all encoders (#594): the models the
            // reference matches, as pick matches them (none for a file name that is ambiguous)
            Map<String, List<String>> models = GgufFiles.models(paths);
            List<String> hits = ref.tag() == null ? List.copyOf(models.keySet()) : GgufFiles.match(models, ref.tag());
            var encoders = hits.isEmpty() ? Optional.<String>empty() : encoders(index, ref, info.commit(), hits.get(0));
            if (encoders.isPresent())
                throw new Refused(ENCODER, ref + (ref.tag() == null ? " holds " : " matches ") + encoders.get() + ".");
            throw several;
        }
        for (String path : picked) {
            long size = info.file(path).map(RepoIndex.RepoFile::size).orElse(-1L);
            total = total < 0 || size < 0 ? -1 : total + size;
            files.add(Json.obj("path", path, "size", size));
        }
        Card read = card(ref);
        Map<String, Object> card = read.json();
        Object license = Json.get(card, "cardData", "license");
        if (license instanceof List<?> l) license = l.isEmpty() ? null : String.join(", ", l.stream().map(String::valueOf).toList());
        if ("other".equals(license) && Json.get(card, "cardData", "license_name") instanceof String named) license = named;
        Object link = Json.get(card, "cardData", "license_link");
        Object gated = card == null ? null : card.get("gated");
        Object architecture = Json.get(card, "gguf", "architecture");
        // clip is a vision projector, which the Hub may report for a repo with one: the model beside it is what runs
        if (architecture instanceof String a && !a.equals("clip") && !ARCHITECTURES.contains(a))
            throw new Refused(ARCHITECTURE, ref.repo() + "'s model is a " + a + " model, which Fornax's engine (llama.cpp) doesn't run.");
        Map<String, Object> header = header(index, ref, info.commit(), picked);
        // an embedding model's encoder that pools nothing is refused as the server would refuse it, not looked up as
        // an embedding model to download and fail to load (#748)
        var encoder = header == null ? Optional.<String>empty() : LocalModels.encoder(header)
                .or(() -> GgufHeader.unpooled(header).map(LocalModels::unpooled));
        if (encoder.isPresent()) throw new Refused(ENCODER, ref + " is " + encoder.get() + ".");
        return Json.obj("id", ref.toString(), "repo", ref.repo(), "revision", ref.revision(), "commit", info.commit(),
                "files", files, "bytesTotal", total, "cardUrl", endpoint + "/" + ref.repo(),
                "license", license instanceof String s && !s.isBlank() ? s : null,
                "licenseLink", link instanceof String s ? licenseLink(s, ref.repo(), info.commit()) : null,
                "gated", gated instanceof String || Boolean.TRUE.equals(gated),
                "architecture", architecture instanceof String a ? a : null,
                // by the rule the server lists it by (#707): an image or video model's file is no chat model, and one
                // whose header doesn't say has no kind
                "kind", header == null ? null : ModelKinds.use(header)
                        .map(u -> LocalModels.kind(ref.toString(), LocalModels.use(ref.toString(), header))).orElse(null),
                "poolingType", header == null ? null : GgufHeader.poolingType(header).orElse(null),
                "textEncoderFor", textEncoderFor(card, header),
                "cardUnreadable", read.unreadable());
    }

    /**
     * The image presets a model is a text encoder for, by their ids, when its card says it is one
     * ({@link ModelCard#textEncoder}: as the Hub gives the card's front matter, {@code cardData}), as
     * {@link Catalog#textEncoderFor} says it of one downloaded (#758): those whose own encoder's shape the start of its
     * GGUF's header fits ({@link TextEncoders#imageSets(TextEncoders.Shape)}), none where it can't be read. Null for
     * any other model, and a card that can't be read.
     */
    static List<String> textEncoderFor(Map<String, Object> card, Map<String, Object> header) {
        Object data = Json.get(card, "cardData");
        if (!(data instanceof Map<?, ?>)) return null;
        var read = new ModelCard(Json.get(data, "pipeline_tag") instanceof String p ? p : null, strings(Json.get(data, "tags")),
                strings(Json.get(data, "base_model")));
        if (!read.textEncoder()) return null;
        var shape = header == null ? Optional.<TextEncoders.Shape>empty() : TextEncoders.shape(header);
        return Catalog.presetIds(shape.map(TextEncoders::imageSets).orElse(List.of()));
    }

    /** A card's value as strings: one string's, or a list's strings. */
    private static List<String> strings(Object v) {
        if (v instanceof String s) return List.of(s);
        if (v instanceof List<?> l) return l.stream().filter(String.class::isInstance).map(String.class::cast).toList();
        return List.of();
    }

    /**
     * The reference a lookup of {@code name} reads, which its answer and its refusals name: {@code name}'s, or for an
     * embedding model or reranker a server knows by a short name ({@link ServerDownloads#knownByName}), its pinned
     * one, which the sheet then gets, so its licence and kind are checked as any reference's are (#598).
     *
     * @throws IllegalArgumentException for a name that is neither
     */
    static ModelRef reference(String name) {
        String known = ServerDownloads.knownByName(name);
        return Pulls.reference(known == null ? name : ServerDownloads.pinnedReference(known));
    }

    /**
     * The metadata at the start of the model's GGUF on the Hub (its first file, of a model in parts), up to its
     * tokenizer's keys ({@link RepoIndex#ggufMetadata}): its architecture, hyperparameters and pooling type, which
     * llama.cpp's converter writes before the tokenizer, and the tokenizer's model ({@code tokenizer.ggml.model}, its
     * first key), which says it is a language model; the tokenizer's arrays after it are most of a header's megabytes
     * and aren't fetched. Null when it can't be read (the Hub refuses or can't be reached, or the bytes aren't a GGUF's, or the
     * tokenizer doesn't start within them): the lookup then says no kind and no pooling type rather than guess, and is
     * answered all the same.
     */
    private static Map<String, Object> header(RepoIndex index, ModelRef ref, String commit, List<String> picked) {
        // an mmproj only when the tag names it alone (ModelRef.pick), so that its header, an encoder's, refuses it
        String model = picked.stream().filter(GgufFiles::isGguf).sorted().findFirst().orElse(null);
        if (model == null) return null;
        // the tokenizer's model (a short string, written first) is read, as it says whether a language model is there
        try {
            return index.ggufMetadata(ref.repo(), commit, model,
                    key -> key.startsWith("tokenizer.") && !key.equals("tokenizer.ggml.model")).orElse(null);
        }
        catch (IOException | IllegalArgumentException e) { return null; }
    }

    /**
     * What several GGUF models a reference matches are, as a refusal says it, when they are all encoders for another
     * model to use ({@link LocalModels#encoders}), so that a lookup naming none of them is refused rather than asked to
     * choose one (#594). They are taken to share one architecture, as a repo's quantizations do, so the header of the
     * first of them ({@code first}), read as {@link #header} reads one, decides for them all. The architecture the Hub's
     * card gives for the repo only spares that read for the whole repo, and when it is a model's: it is the Hub's reading
     * of one of the repo's files, which needn't be one of a tag's matches, nor an encoder's one of these, so a refusal
     * rests on a header that was read. Empty for models,
     * or a mix, as that answer finds them, and when the header can't be read: the lookup then asks for one to be named,
     * as before.
     */
    private Optional<String> encoders(RepoIndex index, ModelRef ref, String commit, String first) {
        if (ref.tag() == null && Json.get(card(ref).json(), "gguf", "architecture") instanceof String a
                && !GgufHeader.ENCODER_ARCHITECTURES.contains(a))
            return Optional.empty();
        Map<String, Object> header = header(index, ref, commit, List.of(first));
        return header == null ? Optional.empty() : LocalModels.encoders(header);
    }

    /**
     * The card's licence link as one the page may open: a web link as it is, or a file in the repo ({@code LICENSE}, as
     * cards often link it) as that file's page at {@code commit}; null for anything else.
     */
    private String licenseLink(String link, String repo, String commit) {
        if (link.startsWith("https://") || link.startsWith("http://")) return link;
        if (!link.matches("[\\w.-]+(/[\\w.-]+)*") || link.matches("(.*/)?\\.+(/.*)?")) return null;
        return endpoint + "/" + repo + "/blob/" + commit + "/" + link;
    }
    private static Set<String> architectures() {
        try (InputStream in = Lookups.class.getResourceAsStream("llama-architectures.txt")) {
            if (in == null) throw new IllegalStateException("llama-architectures.txt is missing from the studio's jar");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().map(String::strip)
                    .filter(l -> !l.isEmpty() && !l.startsWith("#")).collect(Collectors.toUnmodifiableSet());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The refusal {@code e} as the token's ({@link TokenRefused}), when it is: an {@code ACCESS_DENIED}, for a request
     * that sent a token ({@code from}, null for none), of a repo whose public card (read without the token, at
     * {@code main}) says it isn't gated. Null otherwise, and when the card can't be read or doesn't say: the refusal then
     * stands as the Hub gave it.
     */
    TokenRefused tokenRefused(HubException e, TokenFrom from) {
        if (from == null || e.reason() != HubException.Reason.ACCESS_DENIED || e.repo() == null || endpoint == null || offline) return null;
        return ungated(card(e.repo(), "main").json()) ? new TokenRefused(e.repo(), endpoint, from) : null;
    }

    /** Whether a card says its repo isn't gated: {@code "gated": false}, as the Hub gives it for a public repo. */
    private static boolean ungated(Map<String, Object> card) { return card != null && Boolean.FALSE.equals(card.get("gated")); }

    /**
     * A repo's card as read: its {@code json}, or null with why it couldn't be read ({@code unreadable}, in words);
     * {@code tooLarge} when that is because the Hub sent more than {@link #MAX_CARD_BYTES}.
     */
    private record Card(Map<String, Object> json, String unreadable, boolean tooLarge) {
        static Card of(Map<String, Object> json) { return new Card(json, null, false); }

        static Card unreadable(String why) { return new Card(null, why, false); }
    }

    /** The repo's card as the Hub's API gives it, or why it can't be read: the licence is then not stated. */
    private Card card(ModelRef ref) { return card(ref.repo(), ref.revision() == null ? "main" : ref.revision()); }

    /** The repo's card at {@code revision}, read without a token and at most {@link #MAX_CARD_BYTES} of it. */
    private Card card(String repo, String revision) {
        var req = HttpRequest.newBuilder(URI.create(endpoint + "/api/models/" + repo + "/revision/"
                        + URLEncoder.encode(revision, StandardCharsets.UTF_8)))
                .header("User-Agent", "fornax").timeout(CARD_TIMEOUT).GET().build();
        try {
            HttpResponse<InputStream> r = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            byte[] body;
            try (InputStream in = r.body()) {   // closing it unread, or read to the cap, drops the rest
                if (r.statusCode() != 200) return Card.unreadable(repo + "'s card couldn't be read: Hugging Face answered HTTP " + r.statusCode() + ".");
                body = in.readNBytes(MAX_CARD_BYTES + 1);
            }
            if (body.length > MAX_CARD_BYTES)
                return new Card(null, repo + "'s card on Hugging Face is over " + (MAX_CARD_BYTES >> 10) + " KiB, too large for Studio to read.", true);
            return Card.of(Json.object(new String(body, StandardCharsets.UTF_8)));
        } catch (IllegalArgumentException e) {
            return Card.unreadable(repo + "'s card couldn't be read: it isn't a JSON object.");
        } catch (IOException e) {
            return Card.unreadable(repo + "'s card couldn't be read from Hugging Face.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Card.unreadable(repo + "'s card couldn't be read from Hugging Face.");
        }
    }
}
