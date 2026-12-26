package org.fornax4j;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The models an integration test loads: what it needs, never which GPUs it runs on, so that one declaration serves a
 * 16 GB card, a 24 GB one and the 128 GB reference machine alike (#1335). {@link GpuMemoryCondition} reads it under
 * {@code -Pfornax.gpuMemory=<GB>}, and the files it names are what {@code scripts/gpu-tests.sh} downloads.
 *
 * <p>Each entry is a catalogue id or alias ({@code "qwen3-0.6b"}, {@code "song:acestep-turbo"}), whose need is the
 * catalogue's (website/src/data/catalog.json), or a Hub file outside the catalogue as {@code "org/repo/path/in/repo"},
 * whose need is 1.2 times its size there or in the Hugging Face cache. A test needs the largest of what it declares,
 * not the sum: its models load one after another, or are small beside the largest. A Hub file a test finds at a
 * commit (a snapshot path, a pinned {@code Source}) names it, {@code "org/repo/path@commit"}, so that it is downloaded
 * there; a catalogue set's files are downloaded at the catalogue's revisions.
 *
 * <p>On a class, for every test in it, nested classes and subclasses included; on a method, for that test, on top of
 * its class's. Name what the test loads, and nothing it only names: a test that shows {@code "flux2-klein"} is refused
 * by the wrong engine loads nothing of it. {@code @Models({})} says a test loads no model (it writes its own). A file
 * the test needs downloaded but loads onto no GPU (a tokenizer, a header it reads) goes in {@link #reads}: it is
 * downloaded for the test, and needs no GPU memory. {@code ./gradlew checkModels} fails while a test of an {@code *IT}
 * class is covered by none, or one names a model the catalogue hasn't got.
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Models {
    /** What the test loads: catalogue ids or aliases, and {@code org/repo/path[@revision]} Hub files. */
    String[] value() default {};

    /**
     * What the test reads from the Hugging Face cache without loading it onto a GPU, as {@link #value} names them: a
     * set's every file, or one file. Downloaded for it; no part of what it needs.
     */
    String[] reads() default {};
}
