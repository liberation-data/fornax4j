package org.fornax4j.studio;

import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelStatus;
import org.fornax4j.sd.PromptUpsampler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A catalogue image set's prompt upsampler as Studio offers it (fornax-studio#226): FLUX 3 Image Klein's
 * ({@link ModelCatalog#UPSAMPLER}, fornax4j#773), an optional group of the set that is pulled only when asked for
 * ({@code fornax pull flux3-klein --with pup}), as it is larger than the image model's own files. {@code /api/models}
 * gives each image preset whose set has one an {@code "upsampler"} default ({@link #preset}), so the page shows the
 * switch for that model alone, enables it once the group is on disk, and otherwise offers to pull it.
 */
final class Upsamplers {
    private Upsamplers() {}

    /**
     * The catalogue set with an upsampler that {@code id} names (its id or alias, "image:flux3-klein"), or null
     * ({@link PromptUpsampler#set}). By name, so a fine-tune of flux3-klein has none, though its steps and reference
     * images go by its base: its own text encoder may not read the upsampler's captions as the base's does.
     */
    static ModelSet set(String id) { return PromptUpsampler.set(id).orElse(null); }

    /**
     * The {@code "upsampler"} default of an image preset whose set has one: {@code onDisk} (every file of the group on
     * this computer's disk, as the hub's status has it), {@code sizeBytes} (the group's files' sizes where the disk
     * knows each, present or part-downloaded, else null: a size not on disk is the Hub's, which a listing never asks;
     * {@code /api/models/plan} with {@code with} does), {@code pull} (what {@code /api/models/pull} takes to get it:
     * {@code {id, with}}), {@code command} (the same as {@code fornax pull} takes it, for the page to show), and the
     * group's {@code title} and {@code license} (its own, else the set's), for the page to say before it downloads.
     *
     * <p>With a server ({@code hub} null) the group is the server's to have: Studio can't read the server's disk and
     * its listing doesn't say, so {@code onDisk} and {@code sizeBytes} are null (not known, never claimed), and
     * {@code pull} is null, as a server's download route takes no optional group; {@code command} is what to run on
     * the server. A request with {@code upsample} there is refused by the server, its words the stream's error, where
     * the group isn't on its disk.
     */
    static Map<String, Object> preset(ModelSet set, FornaxHub hub) {
        String command = PromptUpsampler.pullCommand(set);
        var group = set.optionalGroup(ModelCatalog.UPSAMPLER).orElseThrow();
        String title = group.title(), license = group.license() != null ? group.license() : set.license();
        if (hub == null) return Json.obj("onDisk", null, "sizeBytes", null, "pull", null, "command", command,
                "title", title, "license", license);
        ModelStatus s = hub.status(set.group(ModelCatalog.UPSAMPLER));
        boolean known = s.parts().stream().allMatch(p -> p.size() >= 0);
        return Json.obj("onDisk", s.available(),
                "sizeBytes", known ? s.parts().stream().mapToLong(ModelStatus.PartStatus::size).sum() : null,
                "pull", Json.obj("id", set.id(), "with", List.of(ModelCatalog.UPSAMPLER)), "command", command,
                "title", title, "license", license);
    }

    /**
     * The listing {@code status} as {@code /api/models} sends it: each image model whose set has an upsampler with
     * its {@link #preset} default among its {@code defaults} (a copy: the preset's own map is shared), the rest as
     * they are. {@code hub} null: with a server.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> listed(Map<String, Object> status, FornaxHub hub) {
        for (Object o : Json.list(status, "models")) {
            if (!(o instanceof Map<?, ?> raw) || !Catalog.Kind.image.name().equals(raw.get("kind"))) continue;
            var m = (Map<String, Object>) raw;
            ModelSet set = m.get("id") instanceof String id ? set(id) : null;
            if (set == null) continue;
            Map<String, Object> defaults = m.get("defaults") instanceof Map<?, ?> d
                    ? new LinkedHashMap<>((Map<String, Object>) d) : new LinkedHashMap<>();
            defaults.put("upsampler", preset(set, hub));
            m.put("defaults", defaults);
        }
        return status;
    }
}
