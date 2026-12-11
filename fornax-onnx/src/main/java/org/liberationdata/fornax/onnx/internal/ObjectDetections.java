package org.liberationdata.fornax.onnx.internal;

import org.liberationdata.fornax.api.DetectRequest;
import org.liberationdata.fornax.api.Detections;
import org.liberationdata.fornax.internal.LoadListener;

/**
 * Detections by fornax-onnx's in-process provider ({@link org.liberationdata.fornax.onnx.OnnxProvider}), for Fornax4j
 * Server's {@code /v1/detections}, on that provider's pool and {@code close()}: the server reaches every engine through
 * a provider, so that its models load, unload and are pinned as every route's are; and fornax-api's
 * {@link org.liberationdata.fornax.api.Detector} in-process, through {@link #detect(String, DetectRequest)}.
 *
 * <p>Here rather than in fornax-core, as {@code Separations} is in fornax-demucs: one engine module implements it, and
 * the server, which depends on that module, calls it.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the server is another module.
 * Don't build on it: it may change or go in any release. Applications detect with fornax-api's {@code Detector}, or with
 * {@code GroundingDino} and {@code Florence2}.
 */
public interface ObjectDetections {

    /**
     * Why no detection can run here, or null where it can: ONNX Runtime's library not found, or found but refused (one
     * older than the binding's API). Asked before a model is looked for, so that a server without the library still
     * starts, lists and loads its other models, and says why a detection can't run rather than failing a load.
     */
    String unavailable();

    /**
     * Refuses what the model by this name can't use of a request, from its catalogue entry, with nothing downloaded or
     * loaded: no labels for a model that looks for what they name (Grounding DINO); labels, a threshold or an overlap for
     * one that names what it finds itself and scores nothing (Florence-2). Each refusal's words begin with the field it
     * refuses ({@code labels}, {@code threshold}, {@code nms_iou}), as {@code Requests}' do. A name that is no
     * detection set here is left to the lookup.
     *
     * @throws IllegalArgumentException for the first value the model can't use
     */
    void check(String model, DetectRequest request);

    /**
     * What the model by this name finds in the request's image, the request checked as a server checks it first
     * ({@code Requests.detect}), then for the model ({@link #check}), and its image decoded upright. The model is found
     * for detection whatever its name says, as the server finds it; {@code loads} is told of its load, and where the
     * call's time went.
     *
     * @throws IllegalArgumentException as the provider's calls throw: {@code ModelRefusedException} for a model the
     *                                  lookup refuses, {@code UnknownModelException} for one not here, and a plain one for a
     *                                  request refused or an image that doesn't decode
     * @throws IllegalStateException    "this Fornax is closed", once the provider is closed or it cut the call off
     */
    Detections detect(String model, DetectRequest request, LoadListener loads);

    /** fornax-api's detection in-process: {@link #detect(String, DetectRequest, LoadListener)}, telling no one. */
    default Detections detect(String model, DetectRequest request) {
        return detect(model, request, LoadListener.NONE);
    }
}
