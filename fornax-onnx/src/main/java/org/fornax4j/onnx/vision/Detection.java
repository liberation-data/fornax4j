package org.fornax4j.onnx.vision;

/**
 * Something a detector found: which of the asked-for labels, where, and how sure the model was (0 to 1; not a
 * calibrated probability, so compare scores within one model only).
 */
public record Detection(String label, float score, Box box) {}
