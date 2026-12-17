package org.fornax4j.studio;

import org.fornax4j.hub.FineTuneOffer;
import org.fornax4j.hub.FineTunePlan;
import org.fornax4j.hub.FineTuneRef;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFacts;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;
import org.fornax4j.hub.ModelStatus;
import org.fornax4j.hub.PartFacts;
import org.fornax4j.hub.Pipelines;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * A model's anatomy, for Studio's Anatomy view and fine-tune picker (fornax4j#899, fornax-studio#290, #890): its parts,
 * what each is ({@link Pipelines}' table, which the server owns, so Studio never invents a pipeline), the edges data flows
 * along, each part's file, where it came from, whether it is on disk, and what its header says ({@link PartFacts}), with
 * whether the model is loaded and its memory. From this computer's disk alone: a {@code GET} never asks the Hub. A
 * fine-tune's plan ({@link #plan}) has the same shape, each part with the repo's files that could be it.
 *
 * <p>A model is named as Studio names it to {@code /api/models/about} ({@code video:ltx-2.5-distilled},
 * {@code chat:org/repo/file.gguf}: what follows the kind, as {@link ModelAbout#afterKind} reads it), or as Fornax4j
 * does: a catalogue alias, an {@code org/name[@revision][:file]} reference, or a fine-tune's
 * {@code <set>+<org/name>[@revision][:variant]}.
 */
final class Anatomy {
    /** The hub of this computer's cache and catalogue. */
    private final Supplier<FornaxHub> hub;
    /** The models listing ({@link ModelListing#status}), whose entries say what is loaded and its memory. */
    private final Supplier<Map<String, Object>> listing;

    Anatomy(Supplier<FornaxHub> hub, Supplier<Map<String, Object>> listing) {
        this.hub = hub;
        this.listing = listing;
    }

    /** A model the id names isn't on this computer, or is no model at all: a 404, in the routes' error shape. */
    static StudioServer.NotFound notFound(String message, String field) { return new StudioServer.NotFound(message, field); }

    /** The set an id names, and whether it is a model of one file found by reference (a {@code form} of single). */
    private record Named(ModelSet set, boolean byReference) {}

    /**
     * The anatomy of the model {@code id} names, from the disk alone.
     *
     * @throws IllegalArgumentException for no id, or one that reads as a reference but isn't one (a 400)
     * @throws StudioServer.NotFound    for one that names nothing on this computer, a fine-tune not pulled included (a 404)
     */
    Map<String, Object> of(String id) {
        FornaxHub h = hub.get();
        Named n = named(id, h);
        ModelSet set = n.set();
        ModelStatus status = h.status(set);
        Pipelines.Pipeline pipeline = pipeline(set, n.byReference());
        List<Object> parts = new ArrayList<>();
        for (ModelStatus.PartStatus st : status.parts())
            parts.add(part(set, base(set, h), st.part(), st, pipeline, null, h));
        if (n.byReference() && parts.size() > 1) splitParameters(parts);
        String name = n.byReference() ? referenceName(set, status) : set.title();
        return document(id.strip(), name, set.kind(), n.byReference() || set.parts().size() == 1 ? "single" : "set",
                n.byReference() ? engine(set) : set.engine(), baseOf(set, h), loaded(set, id.strip(), n.byReference()), pipeline, parts, null, false);
    }

    /**
     * The plan of a fine-tune ({@link FornaxHub#offerFineTune}) as an anatomy: each part its base's or the repo's, with
     * the repo's {@code choices} for it and the one {@code chosen}; a refusal beside the parts, nothing downloaded. Each
     * choice that is one of the offer's variants says, as {@code fornax pull}'s offer does (#976), whether it fits this
     * machine ({@code room}), why not, what its set takes and whether it is downloaded; beside the parts, the variant
     * recommended and the notes to show before the download is asked.
     */
    Map<String, Object> plan(FineTuneOffer offer) {
        FornaxHub h = hub.get();
        FineTunePlan plan = offer.plan();
        ModelSet base = plan.base();
        String offered = offer.role() != null ? offer.role() : base.parts().get(0).role();
        FineTuneOffer.Option recommended = offer.recommended().orElse(null);
        Pipelines.Pipeline pipeline = pipeline(plan.set() != null ? plan.set() : base, false);
        List<Object> parts = new ArrayList<>();
        for (FineTunePlan.RoleChoices rc : plan.roles()) {
            Part own = base.part(rc.role()).orElseThrow();
            Part part;
            Long listedSize = null;
            if (plan.set() != null) part = plan.set().part(rc.role()).orElseThrow();
            else if (rc.chosen() != null) part = new Part(rc.role(), List.of(new Source(plan.ref().repo(), rc.chosen(), plan.commit())));
            else if (rc.kept() || rc.choices().isEmpty()) part = own;
            else part = null;   // several of the repo's files, and none chosen: the person picks one
            if (part != null && !part.equals(own))
                listedSize = rc.choices().stream().filter(c -> c.file().equals(part.primary().file())).findFirst()
                        .map(FineTunePlan.Choice::sizeBytes).orElse(null);
            Map<String, Object> p;
            if (part == null) {
                p = unchosen(rc.role(), plan, pipeline);
            } else {
                ModelStatus.PartStatus st = h.status(ModelSet.of(rc.role(), base.kind(), rc.role(), base.engine(), part)).parts().get(0);
                p = part(base, base, part, st, pipeline, part.equals(own) ? "base" : "fine-tune", h);
                if (p.get("sizeBytes") == null && listedSize != null) p.put("sizeBytes", listedSize);
            }
            List<Object> choices = new ArrayList<>();
            for (FineTunePlan.Choice c : rc.choices()) {
                var choice = Json.obj("repo", c.repo(), "file", c.file(), "precision", c.precision(), "sizeBytes", c.sizeBytes(),
                        "fits", c.fits(), "why", c.why(), "variant", c.variant());
                if (rc.role().equals(offered)) option(offer, offered, c).ifPresent(o -> {
                    choice.put("room", room(o));
                    choice.put("roomWhy", o.why());
                    choice.put("setBytes", o.plan().refusal() == null ? o.setBytes() : null);
                    choice.put("downloaded", o.downloaded());
                    choice.put("recommended", o == recommended);
                });
                choices.add(choice);
            }
            p.put("choices", choices);
            p.put("chosen", rc.chosen());
            parts.add(p);
        }
        String id = plan.ref().toString();
        Object refusal = plan.refusal() == null ? null
                : Json.obj("reason", plan.refusal().reason(), "message", plan.refusal().message());
        var out = document(id, plan.title(), base.kind(), "set", base.engine(), Json.obj("set", base.id(), "repo", ModelAbout.repo(base)),
                loaded(plan.set(), id, false), pipeline, parts, refusal, true);
        // what a pull sends back: the reference pinned to the commit read, and the roles kept; null while refused
        out.put("reference", plan.reference() == null ? null : plan.reference().toString());
        out.put("keep", plan.keep());
        out.put("license", plan.license());
        out.put("gated", plan.gated());
        out.put("baseLicense", offer.baseLicense());
        out.put("recommended", recommended == null ? null : recommended.variant());
        out.put("notes", offer.notes());
        return out;
    }

    /** The offer's option a role's choice is: the one that takes its file, or that its variant names. */
    private static Optional<FineTuneOffer.Option> option(FineTuneOffer offer, String role, FineTunePlan.Choice c) {
        return offer.options().stream().filter(o -> c.file().equals(o.plan().role(role).map(FineTunePlan.RoleChoices::chosen).orElse(null))
                || c.variant() != null && c.variant().equalsIgnoreCase(o.variant())).findFirst();
    }

    /**
     * How an option stands on this machine, in the plan's words: {@code fits}, {@code tight} (little room left) or
     * {@code no} (it can't be run here); null where free memory isn't known (with a server, say) and nothing refuses it.
     */
    static String room(FineTuneOffer.Option o) {
        if (o.plan().refusal() == null && o.fit() == org.fornax4j.MemoryCheck.Fit.UNKNOWN) return null;
        return switch (o.mark()) {
            case FITS -> "fits";
            case LITTLE_ROOM -> "tight";
            case NO -> "no";
        };
    }

    // ---- naming ----

    /**
     * The set an id names, from the disk alone: a catalogue alias (Studio's {@code image:flux2-klein} among them) or a
     * kept fine-tune; else, after its kind ({@code chat:}, {@code video:}), the same, a fine-tune's reference, a model in
     * the cache by Studio's {@code org/repo/path} or by {@code org/name[@revision][:file]}.
     */
    private static Named named(String id, FornaxHub hub) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("id is required");
        String s = id.strip();
        Optional<ModelSet> set = hub.named(s);
        if (set.isPresent()) return new Named(set.get(), false);
        String rest = hasKind(s) ? ModelAbout.afterKind(s) : s;
        if (!rest.equals(s)) {
            set = hub.named(rest);
            if (set.isPresent()) return new Named(set.get(), false);
        }
        if (rest.contains("+")) {   // a fine-tune of a set, which a GET finds only once a pull has kept it
            FineTuneRef ref = FineTuneRef.parse(rest);
            if (hub.fineTuneBaseOf(ref).isEmpty()) throw notFound("no model set named " + ref.base(), "id");
            throw notFound(ref + " isn't on this computer: plan it with /api/models/finetune/plan, and pull it", "id");
        }
        if (!rest.contains("/")) throw notFound("no model named " + s, "id");
        ModelRef ref = reference(rest);
        return hub.onDisk(ref).map(m -> new Named(m, true))
                .orElseThrow(() -> notFound(ref + " isn't in this computer's cache", "id"));
    }

    /** Whether an id starts with one of Studio's kinds and a colon, as its own ids do ({@code chat:}, {@code video:}). */
    private static boolean hasKind(String id) {
        int colon = id.indexOf(':');
        if (colon <= 0) return false;
        String prefix = id.substring(0, colon);
        for (Catalog.Kind k : Catalog.Kind.values()) if (k.name().equals(prefix)) return true;
        return false;
    }

    /**
     * A model in the cache by Studio's id for it, {@code org/repo/path/in/repo} (its chat scan's), or by a reference,
     * {@code org/name[@revision][:file]}.
     *
     * @throws IllegalArgumentException for neither
     */
    private static ModelRef reference(String s) {
        String[] seg = s.split("/", 3);
        if (seg.length == 3 && !s.contains(":") && !s.contains("@")) {
            ModelRef repo = Pulls.reference(seg[0] + "/" + seg[1]);   // a repo's name, never a path
            return new ModelRef(repo.repo(), null, seg[2]);
        }
        return Pulls.reference(s);
    }

    // ---- the document ----

    private static Map<String, Object> document(String id, String name, ModelSet.Kind kind, String form, String engine,
                                                Object base, Object loaded, Pipelines.Pipeline pipeline, List<Object> parts,
                                                Object refusal, boolean planned) {
        var out = Json.obj("id", id, "name", name, "kind", kind == null ? null : kind.name().toLowerCase(Locale.ROOT),
                "form", form, "engine", engine, "base", base, "loaded", loaded,
                "inputs", pipeline.inputs().stream().map(n -> (Object) Json.obj("id", n.id(), "label", n.label())).toList(),
                "outputs", pipeline.outputs().stream().map(n -> (Object) Json.obj("id", n.id(), "label", n.label())).toList(),
                "parts", parts,
                "edges", pipeline.edges().stream().map(e -> (Object) Json.obj("from", e.from(), "to", e.to(), "label", e.label())).toList());
        if (planned) out.put("refusal", refusal);
        return out;
    }

    /**
     * The pipeline of a set: the table's ({@link Pipelines#of}), or for a model of one file found by reference, its
     * kind's ({@link Pipelines#single}), a split GGUF's later files feeding the first. A set the table hasn't (none of
     * the catalogue's) has its parts and no edges.
     */
    private static Pipelines.Pipeline pipeline(ModelSet set, boolean byReference) {
        List<String> roles = set.parts().stream().map(Part::role).toList();
        if (byReference) return Pipelines.single(set.kind(), roles.get(0), roles.subList(1, roles.size()));
        return Pipelines.of(set).orElseGet(() -> {
            Map<String, Pipelines.Role> parts = new LinkedHashMap<>();
            for (String r : roles) parts.put(r, new Pipelines.Role(Pipelines.MODEL, r, "One of the model's files"));
            return new Pipelines.Pipeline(List.of(), List.of(), parts, List.of());
        });
    }

    /** The catalogue set a fine-tune is of, from the hub's catalogue; for any other set, itself. */
    private static ModelSet base(ModelSet set, FornaxHub hub) {
        if (set.fineTune() == null) return set;
        return hub.fineTuneBaseOf(set.fineTune().reference()).orElse(ModelCatalog.base(set));
    }

    /** {@code {set, repo}} of a fine-tune's base: its id and main repo ({@link ModelAbout#repo(ModelSet)}); null for any other set. */
    private static Object baseOf(ModelSet set, FornaxHub hub) {
        if (set.fineTune() == null) return null;
        ModelSet base = base(set, hub);
        return Json.obj("set", set.fineTune().base(), "repo", ModelAbout.repo(base));
    }

    /**
     * One part: its role's entry in the pipeline, its file (the source on disk, else the one a pull downloads), where it
     * came from ({@code base} or {@code fine-tune} for a fine-tune's, else null; {@code from} where the caller knows),
     * whether it is on disk, its precision and size, and the facts of its header where it is on disk.
     */
    private static Map<String, Object> part(ModelSet set, ModelSet base, Part p, ModelStatus.PartStatus st,
                                            Pipelines.Pipeline pipeline, String from, FornaxHub hub) {
        Source src = located(p, hub);
        Pipelines.Role r = pipeline.role(p.role()).orElse(new Pipelines.Role(Pipelines.MODEL, p.role(), "One of the model's files"));
        if (from == null && set.fineTune() != null)
            from = base.part(p.role()).map(own -> own.equals(p)).orElse(false) ? "base" : "fine-tune";
        boolean present = st.state() == ModelStatus.State.PRESENT;
        PartFacts facts = present ? PartFacts.of(st.path()) : PartFacts.named(src.file());
        Map<String, Object> f = new LinkedHashMap<>();
        // the catalogue's record of its own text encoder's model, which a safetensors header doesn't name
        if (Pipelines.TEXT_ENCODER.equals(r.category()) && base.part(p.role()).map(own -> own.equals(p)).orElse(false))
            ModelCatalog.textEncoderShape(base).map(s -> s.architecture()).ifPresent(a -> f.put("architecture", a));
        f.putAll(facts.facts());
        Long size = present ? Long.valueOf(st.size()) : st.state() == ModelStatus.State.PARTIAL && st.size() > 0 ? st.size() : null;
        return Json.obj("id", p.role(), "role", r.category(), "label", r.label(), "about", r.about(), "of", r.of(),
                "file", src.file(), "repo", src.repo(), "revision", src.revision(), "from", from,
                "onDisk", switch (st.state()) { case PRESENT -> "yes"; case PARTIAL -> "partly"; case MISSING -> "no"; },
                "precision", facts.precision(), "sizeBytes", size, "memoryBytes", null, "facts", f);
    }

    /**
     * A split GGUF's parameters: each file's header counts only its own tensors, so the first part (the model) is given
     * the whole model's, every file's added, and its later files ({@code data}) none, so nothing is counted twice. None
     * on the first either where a file isn't on disk, or its header doesn't say.
     */
    @SuppressWarnings("unchecked")
    private static void splitParameters(List<Object> parts) {
        Long total = 0L;
        for (Object p : parts) {
            Object n = ((Map<String, Object>) ((Map<String, Object>) p).get("facts")).get("parameters");
            try {
                total = total != null && n instanceof Long l ? Long.valueOf(Math.addExact(total, l)) : null;
            } catch (ArithmeticException tooMany) {
                total = null;
            }
        }
        for (int i = 0; i < parts.size(); i++) {
            var facts = (Map<String, Object>) ((Map<String, Object>) parts.get(i)).get("facts");
            if (i == 0 && total != null) facts.replace("parameters", total);
            else facts.remove("parameters");
        }
    }

    /** A fine-tune's part the plan couldn't choose (several of the repo's files): no file until the person picks one. */
    private static Map<String, Object> unchosen(String role, FineTunePlan plan, Pipelines.Pipeline pipeline) {
        Pipelines.Role r = pipeline.role(role).orElse(new Pipelines.Role(Pipelines.MODEL, role, "One of the model's files"));
        return Json.obj("id", role, "role", r.category(), "label", r.label(), "about", r.about(), "of", r.of(),
                "file", null, "repo", plan.ref().repo(), "revision", plan.commit(), "from", "fine-tune", "onDisk", "no",
                "precision", null, "sizeBytes", null, "memoryBytes", null, "facts", Json.obj());
    }

    /** The part's source that is in the cache, else its first: the file a pull would download. */
    private static Source located(Part p, FornaxHub hub) {
        for (Source s : p.sources()) if (s.in(hub.cacheRoot()).isPresent()) return s;
        return p.primary();
    }

    /** A model found by reference: its GGUF's own name ({@code general.name}), else its file's name without extension. */
    private static String referenceName(ModelSet set, ModelStatus status) {
        Path first = status.parts().get(0).path();
        String name = first == null ? null : ModelFacts.of(first, false, engine(set)).name();
        if (name != null) return name;
        String file = set.parts().get(0).primary().fileName();
        return file.replaceAll("(?i)(-\\d{5}-of-\\d{5})?\\.(gguf|bin|onnx|safetensors)$", "");
    }

    /** The engine that runs a model of one file found by reference, by its kind and format; null where it can't be told. */
    static String engine(ModelSet set) {
        String f = set.parts().get(0).primary().file().toLowerCase(Locale.ROOT);
        if (f.endsWith(".onnx")) return "onnxruntime";
        if (f.endsWith(".bin")) return "whisper.cpp";
        if (!f.endsWith(".gguf")) return null;
        return set.kind() == ModelSet.Kind.IMAGE || set.kind() == ModelSet.Kind.VIDEO ? "stable-diffusion.cpp" : "llama.cpp";
    }

    // ---- loaded ----

    /**
     * Whether the model is loaded, from the listing ({@link ModelListing#status}): {@code state} ({@code loaded},
     * {@code loading} or {@code unloaded}), {@code memoryBytes} (what it holds, the most any of its entries does, as
     * a model that chats and sees is listed twice) and {@code device} (null: the pool doesn't say which). Its entries are
     * those of this id, of an id naming the same set, or, for a model of one file found by reference, whose first file is
     * its (as Studio lists a GGUF in the cache): never a set's by its first file, which a fine-tune keeping it shares.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> loaded(ModelSet set, String id, boolean byReference) {
        boolean loaded = false, loading = false;
        long bytes = 0;
        Object models = listing.get().get("models");
        for (Object o : models instanceof List<?> l ? l : List.of()) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("id") instanceof String eid) || !matches((Map<String, Object>) m, eid, set, id, byReference)) continue;
            boolean l = Boolean.TRUE.equals(m.get("loaded")), g = Boolean.TRUE.equals(m.get("loading"));
            loaded |= l;
            loading |= g;
            if ((l || g) && m.get("residentBytes") instanceof Number n) bytes = Math.max(bytes, n.longValue());
        }
        String state = loaded ? "loaded" : loading ? "loading" : "unloaded";
        return Json.obj("state", state, "memoryBytes", loaded || loading ? bytes : null, "device", null);
    }

    private static boolean matches(Map<String, Object> entry, String eid, ModelSet set, String id, boolean byReference) {
        if (eid.equalsIgnoreCase(id)) return true;
        if (set == null) return false;
        if (set.isNamed(eid) || set.isNamed(ModelAbout.afterKind(eid))) return true;
        if (!byReference || !(entry.get("parts") instanceof List<?> parts) || parts.isEmpty() || !(parts.get(0) instanceof Map<?, ?> first)) return false;
        Source mine = set.parts().get(0).primary();
        return mine.repo().equals(first.get("repo")) && mine.file().equals(first.get("file"));
    }
}
