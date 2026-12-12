package org.liberationdata.fornax.onnx;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.liberationdata.fornax.NativeLibrary;

/**
 * Whether ONNX Runtime is there for the tests that need it, found as {@link Ort} finds it. Without it they skip, unless
 * {@code -Pfornax.onnx.require=true} (CI's jobs that build the library), where a missing library fails them: a test that
 * skips there would be a claim nobody checked.
 */
public final class OrtAvailable {

    private OrtAvailable() {}

    public static void assume() {
        try {
            NativeLibrary.find(Ort.LIBRARY);
        } catch (UnsatisfiedLinkError e) {
            if (Boolean.getBoolean("fornax.onnx.require")) throw new AssertionError("ONNX Runtime is required here but wasn't found", e);
            assumeTrue(false, "no ONNX Runtime: -Pfornax.onnx.library, or a fornax-onnxruntime natives jar");
        }
    }
}
