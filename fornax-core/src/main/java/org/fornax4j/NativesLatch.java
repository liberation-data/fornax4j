package org.fornax4j;

import org.fornax4j.api.SharedLocations;

import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The backend this JVM's natives load with, recorded by the first library opened and kept, and whether a GPU build of
 * them has run on the CPU (#1273). A native library loads once a process and stays: so a JVM whose
 * {@code fornax.backend} changed after its first library opened would take its next one from another backend's
 * natives, beside the first; and once a GPU build has run without its GPU, nothing makes it stop. Recorded instead, the
 * backend holds for every later library ({@link NativeLibrary#find}), and code that asks for another, or for no CPU
 * after one ran on it ({@link NativeLibrary#require}: the shared server, for its config's), is refused, saying so,
 * rather than run on what it didn't ask for.
 *
 * <p>Only a library opened by {@link NativeLibrary#load} records anything: finding a file is a lookup, which loads
 * nothing (a parent reading the file its worker will load, ONNX Runtime's loader, a library that then fails to open).
 *
 * <p>The JVM's own is {@link #JVM}; a test makes its own, with its own settings and properties.
 */
final class NativesLatch {
    /**
     * The backend this JVM's natives load with.
     *
     * @param backend the backend's name, lower case, as {@code fornax.backend} names it: the one named when the first
     *                library opened, else the one whose natives jar it was taken from ({@link #opened}); null while
     *                neither is known (no backend named, and the libraries so far opened found by
     *                {@code fornax.library.path} or the like, which names none)
     * @param named   whether {@code backend} was named ({@code fornax.backend}, {@code FORNAX_BACKEND}, or a
     *                {@link #require}), rather than the first a natives jar had
     */
    record Choice(String backend, boolean named) {}

    /**
     * What the shared server's natives say where a config rather than this JVM's settings chose them ({@link #require}).
     *
     * @param library  what a library that fails to load adds; null for nothing
     * @param allowCpu what a GPU build that finds no GPU says to run on the CPU anyway; null for the setting's own
     */
    record Advice(String library, String allowCpu) {}

    static final String BACKEND = "fornax.backend";

    /** This JVM's: its settings read as {@link BundledNatives} and {@link GpuCheck} read them, its properties set. */
    static final NativesLatch JVM = new NativesLatch(BundledNatives::requestedBackend, GpuCheck::allowCpu,
            System::setProperty);

    private final Supplier<String> requestedBackend;
    private final BooleanSupplier allowCpu;
    private final BiConsumer<String, String> setProperty;
    private Choice latched;      // guarded by this; null until the first library opens, or a require
    private boolean ranOnCpu;    // guarded by this: a GPU build was let run without its GPU
    private Advice advice;       // guarded by this; null until a require gives some

    /**
     * @param requestedBackend the backend this JVM's settings name now, or null for none
     * @param allowCpu         whether its settings allow the CPU now
     * @param setProperty      sets one of its system properties
     */
    NativesLatch(Supplier<String> requestedBackend, BooleanSupplier allowCpu, BiConsumer<String, String> setProperty) {
        this.requestedBackend = requestedBackend;
        this.allowCpu = allowCpu;
        this.setProperty = setProperty;
    }

    /** The backend once recorded; null before any library opened or was required. */
    synchronized Choice recorded() { return latched; }

    /** The backend a library would be taken from now: the recorded one, else this JVM's settings, recording nothing. */
    synchronized Choice current() { return latched != null ? latched : settings(); }

    /**
     * A library has just opened, taken from {@code dirBackend}'s natives jar (null for one found by
     * {@code fornax.library.path} or the like, or a backend-neutral one): records the backend from this JVM's settings
     * if nothing was before; and where none was named, the jar's, so that the JVM's other libraries come from it too,
     * never from a backend a later jar prefers. Nothing more once one is known. Called under this latch's lock with
     * the find and the open, so that no {@link #require} lands between them.
     */
    synchronized Choice opened(String dirBackend) {
        if (latched == null) latched = settings();
        if (latched.backend() == null && dirBackend != null) latched = new Choice(dirBackend, false);
        return latched;
    }

    /**
     * A GPU build has found no GPU ({@link GpuCheck}): whether this JVM's settings let it run on the CPU now, and if
     * they do, records for good that one did. One step under this latch's lock, so that a {@link #require} of
     * {@code allowCpu=false} is either seen by the check or sees what it let run.
     */
    synchronized boolean runOnCpu() {
        boolean allowed = allowCpu.getAsBoolean();
        if (allowed) ranOnCpu = true;
        return allowed;
    }

    /** Whether a GPU build of this JVM's natives has run on the CPU ({@link #runOnCpu}). */
    synchronized boolean ranOnCpu() { return ranOnCpu; }

    /**
     * Whether {@code work} runs on the CPU ({@link GpuWork#onCpu}, #1436): it isn't on the GPU, or this JVM's GPU build
     * was let run on the CPU for want of a GPU ({@link #runOnCpu}), which runs every model of it there.
     */
    boolean onCpu(GpuWork work) { return !work.onGpu() || ranOnCpu(); }

    /** What the last {@link #require} with advice gave; null before one. */
    synchronized Advice advice() { return advice; }

    /**
     * {@link NativeLibrary#require}: refused when this JVM's natives already have another backend than {@code backend},
     * or are of no backend it knows, or when {@code allowCpu} is false and a GPU build already ran on the CPU. Else
     * sets {@code fornax.backend} and {@code fornax.allowCpu} to what is asked (each only when not null), for good,
     * as the workers are given them too, and records the backend asked if nothing was before (one that asks none
     * records nothing, so that a later one may still ask one while no library has opened); and where there is advice,
     * records it and marks the JVM a shared server's ({@link SharedLocations#SERVER_PROPERTY}), whether or not a
     * library has loaded.
     *
     * @throws IllegalStateException naming {@code source}, saying what this JVM already runs and what is asked
     */
    synchronized Choice require(String backend, Boolean allowCpu, String source, String libraryAdvice,
            String allowCpuAdvice) {
        String b = normal(backend);
        boolean otherBackend = latched != null && b != null && !b.equals(latched.backend());
        boolean noCpu = Boolean.FALSE.equals(allowCpu) && ranOnCpu;
        if (otherBackend)
            throw new IllegalStateException("This JVM already runs " + describe(latched.backend()) + "; " + source
                    + " asks for " + describe(b) + ". Natives load once per JVM: start the server in its own JVM, or "
                    + "set the same backend.");
        if (noCpu)
            throw new IllegalStateException("This JVM already ran a GPU build of its natives on the CPU, as "
                    + GpuCheck.ALLOW_CPU + " let it; " + source + " asks for allow-cpu false. Natives load once per JVM:"
                    + " start the server in its own JVM, or set allow-cpu true.");
        if (b != null) setProperty.accept(BACKEND, b);
        if (allowCpu != null) setProperty.accept(GpuCheck.ALLOW_CPU, allowCpu.toString());
        if (libraryAdvice != null || allowCpuAdvice != null) {
            advice = new Advice(libraryAdvice, allowCpuAdvice);
            setProperty.accept(SharedLocations.SERVER_PROPERTY, "true");
        }
        if (latched == null && b != null) latched = settings();
        return current();
    }

    private Choice settings() {
        String b = normal(requestedBackend.get());
        return new Choice(b, b != null);
    }

    private static String normal(String backend) {
        return backend == null || backend.isBlank() ? null : backend.trim().toLowerCase(Locale.ROOT);
    }

    private static String describe(String backend) {
        return backend != null ? backend + " natives"
                : "natives of no backend it knows (found by fornax.library.path or the like)";
    }
}
