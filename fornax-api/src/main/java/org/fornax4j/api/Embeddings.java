package org.fornax4j.api;

/** One normalised vector per text, in order, and the tokens the texts took. */
public record Embeddings(float[][] vectors, int tokens) {}
