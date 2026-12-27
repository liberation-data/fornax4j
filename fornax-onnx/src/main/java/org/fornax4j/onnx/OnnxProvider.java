package org.fornax4j.onnx;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import org.fornax4j.FailableModel;
import org.fornax4j.GpuWork;
import org.fornax4j.InProcessProvider;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.ModelFailedException;
import org.fornax4j.Worker;
import org.fornax4j.api.Capability;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Detections;
import org.fornax4j.api.Detector;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Model;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.onnx.internal.ObjectDetections;
import org.fornax4j.onnx.vision.Box;
import org.fornax4j.onnx.vision.Detection;
import org.fornax4j.onnx.vision.Florence2;
import org.fornax4j.onnx.vision.GroundingDino;
import org.fornax4j.onnx.vision.Rgb;

/**
 * Detection in-process, through ONNX Runtime: with fornax-onnx on the classpath, {@code Fornax.open()} lists and keeps
 * the catalogue's detection sets ({@code grounding-dino-tiny}, {@code florence-2-base}) in the one pool its other
 * engines share, and runs them as fornax-api's {@link Detector}, so a detector is found, admitted, loaded, pinned and
 * unloaded as every engine's model is. {@link InProcessProvider} has the rest: names, downloads, the pool, closing.
 * Catalogue sets only: an ONNX file named by reference or path is no detector it can tell how to prompt. Fornax4j
 * Server runs it too, through {@link ObjectDetections}, for {@code /v1/detections}.
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}.
 */
public final class OnnxProvider extends InProcessProvider implements ObjectDetections {

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override
        public LocalProvider create(FornaxConfig config, Shared shared) {
            return new OnnxProvider(shared);
        }
    }

    /** The catalogue engine whose sets this runs ({@code ModelSet.engine}). */
    static final String ENGINE = "onnxruntime";

    /**
     * The most an image to detect in may be once decoded: the image-edit limits a request is checked against first
     * ({@link Requests#detectImage}), its side bounded only by its pixels.
     */
    static final Rgb.Limits LIMITS = new Rgb.Limits(Requests.MAX_EDIT_IMAGE_BYTES, Integer.MAX_VALUE, Requests.MAX_EDIT_IMAGE_PIXELS);

    /**
     * The detection sets this runs, each its own way: how a set is loaded, what it takes of a request, and what a
     * detection takes besides its files. A set is one or the other by its parts ({@link #of}), so the provider loads,
     * checks and runs each without knowing it by name.
     */
    enum Family {
        /** Grounding DINO: looks for what labels name, and scores each find. */
        GROUNDING_DINO(GROUNDING_DINO_WORKING_BYTES) {
            @Override AutoCloseable load(Found f, Worker.Options worker) {
                return GroundingDino.open(f.set(), f::file, OrtSession.Options.defaults(), worker);
            }

            @Override void check(ModelSet set, DetectRequest r) {
                if (r.labels().isEmpty())
                    throw new IllegalArgumentException("labels is required by " + set.title() + ": it looks for what "
                            + "labels name, so give at least one; a model that names what it finds itself (Florence-2) "
                            + "takes none");
            }

            @Override Detections detect(AutoCloseable model, Rgb image, DetectRequest r) {
                return detections(image, ((GroundingDino) model).detect(image, r.labels(), options(r)));
            }
        },

        /**
         * Florence-2's {@code <OD>}: finds and names the things in an image itself, so it takes no labels. Its boxes are
         * text it writes, with no score, and it merges none, so it takes no threshold or overlap either: refused, rather
         * than ignored, so a caller isn't left thinking they did something. A cap keeps the first it wrote.
         */
        FLORENCE_2(FLORENCE_2_WORKING_BYTES) {
            @Override AutoCloseable load(Found f, Worker.Options worker) {
                return Florence2.open(f.set(), f::file, OrtSession.Options.defaults(), worker);
            }

            @Override void check(ModelSet set, DetectRequest r) {
                String title = set.title();
                if (!r.labels().isEmpty())
                    throw new IllegalArgumentException("labels aren't taken by " + title + ": it finds the things in an "
                            + "image and names them itself, so send none; to look for what labels name, use a model that "
                            + "takes them (Grounding DINO)");
                if (r.threshold() != null)
                    throw new IllegalArgumentException("threshold isn't taken by " + title + ": it gives its boxes no "
                            + "score, so there is nothing to compare one with");
                if (r.nmsIou() != null)
                    throw new IllegalArgumentException("nms_iou isn't taken by " + title + ": it merges no boxes, as it "
                            + "gives them no score to choose the better by");
            }

            @Override Detections detect(AutoCloseable model, Rgb image, DetectRequest r) {
                return detections(image, (Florence2.Boxes) ((Florence2) model).run(image, Florence2.Task.OD).answer(), r);
            }
        };

        /** What a detection takes besides the set's files, counted in its size in the pool's budget. */
        final long workingBytes;

        Family(long workingBytes) {
            this.workingBytes = workingBytes;
        }

        /** The family of a catalogue detection set: Florence-2's by its decoder, else Grounding DINO's. */
        static Family of(ModelSet set) {
            return Florence2.isFlorence2(set) ? FLORENCE_2 : GROUNDING_DINO;
        }

        /**
         * Loads the set from the files the runtime found for it, by role. ONNX Runtime's default threads, on the CPU; its
         * sessions' workers, where {@code fornax.isolation} asks for them, started with {@code worker}.
         */
        abstract AutoCloseable load(Found f, Worker.Options worker);

        /**
         * Refuses what the model can't use, before it is loaded: each refusal's words begin with the field it refuses,
         * as {@link Requests}' do, so a server answers a 400 on that field.
         */
        abstract void check(ModelSet set, DetectRequest r);

        /** The model's run on the image, decoded upright, with the request's settings: its finds as fornax-api's. */
        abstract Detections detect(AutoCloseable model, Rgb image, DetectRequest r);
    }

    /**
     * What a Grounding DINO detection takes besides the set's files: the most the process grew by, above its idle size
     * and the model file's, measured for {@code grounding-dino-tiny} on the CPU through Fornax4j Server (idle 140 MB;
     * 2538 MB after a first 800x800 detection loaded the model; 3809 MB after a 3200x2000 image, less the 719 MB file).
     * ONNX Runtime's own share is about 1.7 GB, the same for any image, as the model always runs at 800x800; the rest is
     * a large image decoded in Java. Rounded up to 3 GiB.
     */
    static final long GROUNDING_DINO_WORKING_BYTES = 3L << 30;

    /**
     * What a Florence-2 detection takes besides the set's files, measured as {@link #GROUNDING_DINO_WORKING_BYTES} was,
     * for {@code florence-2-base} on the CPU through Fornax4j Server: idle 142 MB; 2379 MB after a first 800x800
     * detection loaded the model; 2939 MB after a 3200x2000 image. It kept growing over later detections, as ONNX
     * Runtime kept what longer answers' decoder caches took, and levelled off at 4368 MB after about 20 detections of
     * four images up to 3024x2004, less the 1038 MB of files: 3188 MB. Those answers were
     * short (seven boxes at most), so to that is added the decoder's cache for the longest answer the generation config
     * allows, 3 beams of 1024 tokens, about 0.5 GB ({@link Florence2.Options}). Rounded up to 4 GiB.
     */
    static final long FLORENCE_2_WORKING_BYTES = 4L << 30;

    OnnxProvider(Shared shared) {
        super(shared, EnumSet.of(Capability.DETECTION), Set.of(ENGINE), false);
    }

    /** How a set is loaded, given its family: {@link Family#load}, but in tests, which load no model. */
    interface Opener {
        AutoCloseable load(Family family, Found f, Worker.Options worker);
    }

    /** {@link Family#load}; a test's stand-in, which sees what the load is given. */
    volatile Opener opener = Family::load;

    @Override
    protected long extraBytes(Found f) {
        return Family.of(f.set()).workingBytes;
    }

    @Override
    protected Model model(String id, Set<Capability> traits) {
        return new Handle(id, traits);
    }

    /**
     * The set's family's load ({@link Family#load}): the session runs where {@code Isolation.configured()} says, in a
     * worker given the runtime's environment (#1273).
     */
    @Override
    protected AutoCloseable load(Found f) {
        Family family = Family.of(f.set());
        AutoCloseable model = opener.load(family, f, workerOptions());
        return new Loaded(f.set().title(), model, (image, r) -> family.detect(model, image, r));
    }

    /**
     * Nothing to stop: this binding has no way yet to cut a run of ONNX Runtime short from another thread. A call that
     * {@code close()} cuts off fails once its runs return, as {@link InProcessProvider#call} checks then.
     */
    @Override
    protected void stop(AutoCloseable model) {}

    /** ONNX Runtime's library, found and loaded once for the process ({@link Ort#unavailable}). */
    @Override
    public String unavailable() {
        return Ort.unavailable();
    }

    /**
     * Refuses what this catalogue set can't use of the request ({@link Family#check}), from its catalogue entry alone. A
     * name that is no catalogue set of this engine is left to the lookup, which refuses it in its own words.
     */
    @Override
    public void check(String model, DetectRequest request) {
        ModelCatalog.byName(model).filter(s -> s.kind() == ModelSet.Kind.DETECTION && ENGINE.equals(s.engine()))
                .ifPresent(set -> Family.of(set).check(set, request));
    }

    /**
     * The request checked as a server checks it ({@link Requests#detect}), then for the model ({@link #check}), its
     * image decoded upright within the same limits, then the model's run on it, by its family.
     */
    @Override
    public Detections detect(String model, DetectRequest request, LoadListener loads) {
        Requests.detect(request);
        check(model, request);
        Rgb image = Rgb.decodeUpright(request.image(), LIMITS);
        return call(model, Capability.DETECTION, loads, (Loaded m) -> m.detect(image, request));
    }

    /**
     * A loaded detection set as the pool holds it: its family's run on it, and, once ONNX Runtime failed in it (a run
     * that broke a session, as an allocation that failed does, or any other of the runtime's errors: the inputs are
     * Fornax's own, so none is the request's fault), a {@link FailableModel} that has failed, so that the pool closes
     * it and the next call loads it again. That run throws fornax-core's {@link ModelFailedException}, the runtime's
     * words in it for the log, which a caller is told only as fornax-api's fixed message, in-process and by a server
     * (a 503), as every engine's failed model is.
     */
    static final class Loaded implements FailableModel, GpuWork {
        private final String title;
        private final AutoCloseable model;
        private final BiFunction<Rgb, DetectRequest, Detections> run;
        private volatile String failure;

        Loaded(String title, AutoCloseable model, BiFunction<Rgb, DetectRequest, Detections> run) {
            this.title = title;
            this.model = model;
            this.run = run;
        }

        Detections detect(Rgb image, DetectRequest request) {
            if (failure != null) throw new ModelFailedException(title + " failed in an earlier run: " + failure);
            try { return run.apply(image, request); }
            catch (RuntimeFailure | SessionBroken e) {
                failure = "ONNX Runtime failed: " + e.getMessage();
                var failed = new ModelFailedException(title + " failed: " + failure);
                failed.initCause(e);
                throw failed;
            }
        }

        @Override public boolean failed() { return failure != null; }

        @Override public String failure() { return failure; }

        /** ONNX Runtime runs it on the CPU ({@link OrtSession}): its detections take no turn of the GPU's gate. */
        @Override public boolean onGpu() { return false; }

        @Override public void close() {
            try { model.close(); }
            catch (RuntimeException e) { throw e; }
            catch (Exception e) { throw new IllegalStateException(e); }
        }
    }

    /** The request's threshold, cap and overlap over Grounding DINO's own ({@link GroundingDino.Options#defaults()}). */
    static GroundingDino.Options options(DetectRequest r) {
        var d = GroundingDino.Options.defaults();
        return new GroundingDino.Options(r.threshold() != null ? r.threshold() : d.threshold(),
                r.nmsIou() != null ? r.nmsIou() : d.nmsIou(), r.maxDetections() != null ? r.maxDetections() : d.maxDetections());
    }

    /** What the model found, as fornax-api's: the image's size, and each box in its pixels, in the model's order (best first). */
    static Detections detections(Rgb image, List<Detection> found) {
        return new Detections(image.width(), image.height(), found.stream()
                .map(d -> new Detections.Detection(d.label(), d.score(), d.box().x0(), d.box().y0(), d.box().x1(), d.box().y1()))
                .toList());
    }

    /**
     * What Florence-2 found, as fornax-api's: the image's size, and each box in its pixels with the model's name for it
     * and no score, in the order it wrote them, the first {@code maxDetections} if the request caps them. Each box is
     * clipped to the image, as Grounding DINO's are: a bin Florence-2 writes past its last ({@code <loc_999>}) would
     * put a corner outside it.
     */
    static Detections detections(Rgb image, Florence2.Boxes found, DetectRequest r) {
        var boxes = found.boxes().stream();
        if (r.maxDetections() != null) boxes = boxes.limit(r.maxDetections());
        return new Detections(image.width(), image.height(), boxes.map(l -> {
            Box b = l.box().clip(image.width(), image.height());
            return new Detections.Detection(l.label(), null, b.x0(), b.y0(), b.x1(), b.y1());
        }).toList());
    }

    /** A catalogue detection set as a {@link Detector}. */
    final class Handle extends InProcessProvider.Handle implements Detector {
        Handle(String id, Set<Capability> traits) {
            super(id, traits);
        }

        @Override
        public Detections detect(DetectRequest request) {
            need(Capability.DETECTION);
            return OnnxProvider.this.detect(id(), request);
        }
    }
}
