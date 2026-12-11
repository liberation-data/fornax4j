package org.liberationdata.fornax.bench;

import com.fasterxml.jackson.databind.DeserializationFeature;
import org.liberationdata.fornax.hub.ModelSet.Kind;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import static org.liberationdata.fornax.bench.Benchmarks.JSON;

/**
 * The catalogue's measured memory and speed ({@code website/src/data/catalogue-benchmarks.json}): for each catalogue
 * model, by its id, what one run of it through the {@code fornax} command used and how fast it went, on each hardware
 * profile and backend it was measured on. The Models page's {@code catalog.json} (#421) joins on the model's id. The
 * method and caveats are on the site's "Catalogue measurements" page.
 *
 * @param schemaVersion the file's layout; {@link #read} accepts only {@value #SCHEMA_VERSION}
 * @param about         what the file is, in a sentence
 * @param units         what each figure measures, by field name
 * @param profiles      the hardware the figures come from, by profile name ({@code strix-halo-128gb})
 * @param caveats       what each caveat code a result carries means
 * @param notMeasured   why a catalogue model has no figures, by its id
 * @param models        the figures, by catalogue id
 */
record CatalogueBenchmarks(int schemaVersion, String about, Map<String, String> units, Map<String, Profile> profiles,
                           Map<String, String> caveats, Map<String, String> notMeasured, Map<String, Model> models) {

    static final int SCHEMA_VERSION = 1;

    /** A section left out is read as empty, so that what refers to it is a listed problem rather than an NPE. */
    CatalogueBenchmarks {
        units = units == null ? Map.of() : units;
        profiles = profiles == null ? Map.of() : profiles;
        caveats = caveats == null ? Map.of() : caveats;
        notMeasured = notMeasured == null ? Map.of() : notMeasured;
        models = models == null ? Map.of() : models;
    }

    /**
     * A machine the figures were measured on, named by what it is rather than which one it was. {@code name} is how a
     * page shows it.
     */
    record Profile(String name, String cpu, String gpu, int memoryGb, boolean unifiedMemory, String os,
                   List<String> backends) {}

    /** One model's figures: {@code results} by profile name, then by backend ({@code vulkan}, {@code hip}, ...). */
    record Model(Kind kind, Map<String, Map<String, Result>> results) {}

    /**
     * One run of a model on one profile and backend. Exactly one of {@code chat}, {@code image} and {@code audio} is
     * set, the one in the units of the model's kind.
     *
     * @param date         the day it was measured, ISO-8601
     * @param fornaxCommit the fornax4j commit the {@code fornax} command was built from
     * @param peakRssGiB   the process's peak resident set size
     * @param peakGpuGiB   the rise in GPU memory in use during the run, or null where it wasn't measured
     * @param loadSeconds  how long the model took to load, as the command reports it; for chat and vision, the faster
     *                     of the short and long prompts' runs
     * @param cpuLoad      the machine's 1-minute load average as each step started, by step
     * @param caveats      codes from {@link CatalogueBenchmarks#caveats()} that qualify these figures; none if absent
     */
    record Result(String date, String fornaxCommit, double peakRssGiB, Double peakGpuGiB, double loadSeconds,
                  ChatSpeed chat, ImageSpeed image, AudioSpeed audio, Map<String, Double> cpuLoad,
                  List<String> caveats) {
        Result {
            cpuLoad = cpuLoad == null ? Map.of() : Map.copyOf(cpuLoad);
            caveats = caveats == null ? List.of() : List.copyOf(caveats);
        }
    }

    /** Decode speed after a short prompt and after an ~8k-token one, and the long prompt's prefill speed. */
    record ChatSpeed(double shortTokPerSec, int shortGenTokens, double longTokPerSec, int longGenTokens,
                     int longPromptTokens, double longFirstTokenSeconds, double prefill8kTokPerSec) {}

    /** Seconds per sampling step and per image, at the size and step count the image was made with. */
    record ImageSpeed(double secondsPerStep, double secondsPerImage, int width, int height, int steps) {}

    /** The real-time factor: processing seconds over seconds of audio made or read. */
    record AudioSpeed(double rtf, double audioSeconds, double processingSeconds) {}

    /**
     * Reads the file and checks that it holds together: a known schema version, every result on a declared profile
     * and one of its backends, figures in its model's kind's units, and caveat codes that are declared. Whether each
     * id is in the catalogue is the test's to check, so that a renamed model fails the build rather than a read. A
     * figure left out is refused rather than read as 0.
     */
    static CatalogueBenchmarks read(Path file) throws IOException {
        CatalogueBenchmarks data = JSON.readerFor(CatalogueBenchmarks.class)
                .with(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).readValue(file.toFile());
        List<String> problems = data.problems();
        if (!problems.isEmpty()) throw new IOException(file + ": " + String.join("; ", problems));
        return data;
    }

    /** What's inconsistent in this data, one line each; empty when nothing is. */
    List<String> problems() {
        List<String> problems = new ArrayList<>();
        if (schemaVersion != SCHEMA_VERSION) {
            problems.add("schemaVersion " + schemaVersion + ", not " + SCHEMA_VERSION);
        }
        models.forEach((id, model) -> {
            if (model.kind() == null || model.results() == null) {
                problems.add(id + ": no " + (model.kind() == null ? "kind" : "results"));
                return;
            }
            model.results().forEach((profile, byBackend) -> byBackend.forEach((backend, r) ->
                    problems.addAll(problems(id + " on " + profile + "/" + backend, model.kind(), profile, backend, r))));
        });
        return problems;
    }

    private List<String> problems(String where, Kind kind, String profile, String backend, Result r) {
        List<String> problems = new ArrayList<>();
        Profile p = profiles.get(profile);
        if (p == null) problems.add(where + ": no profile " + profile);
        else if (!p.backends().contains(backend)) problems.add(where + ": " + profile + " has no backend " + backend);
        String units = units(kind);
        List<String> set = Stream.of(r.chat() != null ? "chat" : null, r.image() != null ? "image" : null,
                r.audio() != null ? "audio" : null).filter(Objects::nonNull).toList();
        if (!set.equals(List.of(units))) {
            problems.add(where + ": a " + kind + " model's figures go in " + units + ", not " + set);
        }
        try {
            if (r.date() == null) problems.add(where + ": no date");
            else LocalDate.parse(r.date());
        } catch (DateTimeParseException e) {
            problems.add(where + ": date " + r.date() + " isn't ISO-8601");
        }
        r.caveats().stream().filter(c -> !caveats.containsKey(c))
                .forEach(c -> problems.add(where + ": undeclared caveat " + c));
        return problems;
    }

    /** Which of a result's figure blocks a model of this kind fills. */
    static String units(Kind kind) {
        return switch (kind) {
            case CHAT, VISION -> "chat";
            case IMAGE -> "image";
            case SPEECH, TRANSCRIPTION, SONG, VAD -> "audio";
            case EMBEDDING, RERANK, VIDEO, DETECTION, SEGMENTATION -> "none (not measured)";
        };
    }
}
