package org.liberationdata.fornax.onnx;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.DetectRequest;
import org.liberationdata.fornax.api.Detections;
import org.liberationdata.fornax.api.Detector;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.internal.LoadListener;
import org.liberationdata.fornax.onnx.internal.ObjectDetections;
import org.liberationdata.fornax.onnx.vision.Detection;
import org.liberationdata.fornax.onnx.vision.GroundingDino;
import org.liberationdata.fornax.onnx.vision.Rgb;

/**
 * Detection in-process, through ONNX Runtime: with fornax-onnx on the classpath, {@code Fornax.open()} lists and keeps
 * the catalogue's detection sets ({@code grounding-dino-tiny}) in the one pool its other engines share, and runs them as
 * fornax-api's {@link Detector}, so a detector is found, admitted, loaded, pinned and unloaded as every engine's model
 * is. {@link InProcessProvider} has the rest: names, downloads, the pool, closing. Catalogue sets only: an ONNX file
 * named by reference or path is no detector it can tell how to prompt. Fornax4j Server runs it too, through
 * {@link ObjectDetections}, for {@code /v1/detections}.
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
     * What a detection takes besides the set's files, counted in its size in the pool's budget: the most the process
     * grew by, above its idle size and the model file's, measured for {@code grounding-dino-tiny} on the CPU through
     * Fornax4j Server (idle 140 MB; 2538 MB after a first 800x800 detection loaded the model; 3809 MB after a 3200x2000
     * image, less the 719 MB file). ONNX Runtime's own share is about 1.7 GB, the same for any image, as the model
     * always runs at 800x800; the rest is a large image decoded in Java. Rounded up to 3 GiB.
     */
    static final long WORKING_BYTES = 3L << 30;

    OnnxProvider(Shared shared) {
        super(shared, EnumSet.of(Capability.DETECTION), Set.of(ENGINE), false);
    }

    @Override
    protected long extraBytes(Found f) {
        return WORKING_BYTES;
    }

    @Override
    protected Model model(String id, Set<Capability> traits) {
        return new Handle(id, traits);
    }

    /** ONNX Runtime's default threads, on the CPU: the session runs where {@code Isolation.configured()} says. */
    @Override
    protected AutoCloseable load(Found f) {
        return GroundingDino.open(f.set(), f::file, OrtSession.Options.defaults());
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
     * The request checked as a server checks it ({@link Requests#detect}), its image decoded upright within the same
     * limits, then the model's run on it.
     */
    @Override
    public Detections detect(String model, DetectRequest request, LoadListener loads) {
        Requests.detect(request);
        Rgb image = Rgb.decodeUpright(request.image(), LIMITS);
        GroundingDino.Options options = options(request);
        return call(model, Capability.DETECTION, loads,
                (GroundingDino d) -> detections(image, d.detect(image, request.labels(), options)));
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
