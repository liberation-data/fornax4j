package org.fornax4j;

import org.fornax4j.api.SharedLocations;

import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The backend and CPU opt-in this JVM's natives load with, recorded by the first load and kept (#1273). A native library
 * loads once a process and stays: so a JVM whose {@code fornax.backend} or {@code fornax.allowCpu} changed after its
 * first library loaded would take its next one from another backend's natives, beside the first, or check a GPU it
 * already runs without by another rule. Recorded instead, the choice holds for every later library
 * ({@link NativeLibrary#find}), and code that asks for another ({@link NativeLibrary#require}: the shared server, for
 * its config's) is refused, saying so, rather than run on what it didn't ask for.
 *
 * <p>The JVM's own is {@link #JVM}; a test makes its own, with its own settings and properties.
 */
final class NativesLatch {
    /**
     * What this JVM's natives load with.
     *
     * @param backend        the backend's name, lower case, as {@code fornax.backend} names it: the one named when the
     *                       first library loaded, else the one a natives jar was first taken from ({@link #chose});
     *                       null while neither is known (no backend named, and the libraries so far found by
     *                       {@code fornax.library.path} or the like, which names none)
     * @param named          whether {@code backend} was named ({@code fornax.backend}, {@code FORNAX_BACKEND}, or a
     *                       {@link #require}), rather than the first a natives jar had
     * @param allowCpu       whether a GPU build may run on the CPU ({@code fornax.allowCpu}, {@code FORNAX_ALLOW_CPU})
     * @param libraryAdvice  what a library that fails to load adds, where a config rather than this JVM's settings chose
     *                       the natives ({@link #require}: the shared server's); null elsewhere
     * @param allowCpuAdvice what a GPU build that finds no GPU says to run on the CPU anyway, where a config chose them;
     *                       null elsewhere, for the setting's own advice
     */
    record Choice(String backend, boolean named, boolean allowCpu, String libraryAdvice, String allowCpuAdvice) {}

    static final String BACKEND = "fornax.backend";

    /** This JVM's: its settings read as {@link BundledNatives} and {@link GpuCheck} read them, its properties set. */
    static final NativesLatch JVM = new NativesLatch(BundledNatives::requestedBackend, GpuCheck::allowCpu,
            System::setProperty);

    private final Supplier<String> requestedBackend;
    private final BooleanSupplier allowCpu;
    private final BiConsumer<String, String> setProperty;
    private Choice latched;   // guarded by this; null until the first load or require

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

    /** The choice, recorded now from this JVM's settings if nothing was before: as a library is about to load. */
    synchronized Choice first() {
        if (latched == null) latched = settings(null, null);
        return latched;
    }

    /** The choice once recorded; null before any library loaded or was required. */
    synchronized Choice recorded() { return latched; }

    /**
     * The choice a load would take now: the recorded one, else this JVM's settings, recording nothing. For a look for
     * a library that may be no backend's (ONNX Runtime's) or not there at all, which settles nothing.
     */
    synchronized Choice current() { return latched != null ? latched : settings(null, null); }

    /**
     * {@code backend}, the backend a natives jar's library was taken from: recorded, from this JVM's settings, if
     * nothing was before; and where none was named, kept, so that the JVM's other libraries come from it too, never
     * from a backend a later jar prefers. Nothing more once one is known.
     */
    synchronized void chose(String backend) {
        first();
        if (latched.backend() == null && backend != null)
            latched = new Choice(backend, false, latched.allowCpu(), latched.libraryAdvice(), latched.allowCpuAdvice());
    }

    /**
     * {@link NativeLibrary#require}: with nothing loaded yet, sets {@code fornax.backend} and {@code fornax.allowCpu}
     * to what is asked ({@code backend} and {@code allowCpu}, each only when not null), once and for good, as the
     * workers are given them too; and where there is advice, the JVM marked a shared server's
     * ({@link SharedLocations#SERVER_PROPERTY}). Then records them, with the advice. Once something has loaded, or was
     * required already: nothing, for the same choice; and for another, refused. The CPU opt-in counts only for natives
     * a GPU check may refuse: not CPU natives, nor Metal's.
     *
     * @throws IllegalStateException naming {@code source}, when this JVM's natives already have another backend or
     *                               CPU opt-in, or a backend is asked of natives whose backend isn't known
     */
    synchronized Choice require(String backend, Boolean allowCpu, String source, String libraryAdvice,
            String allowCpuAdvice) {
        String b = normal(backend);
        if (latched == null) {
            if (b != null) setProperty.accept(BACKEND, b);
            if (allowCpu != null) setProperty.accept(GpuCheck.ALLOW_CPU, allowCpu.toString());
            if (libraryAdvice != null || allowCpuAdvice != null) setProperty.accept(SharedLocations.SERVER_PROPERTY, "true");
            return latched = settings(libraryAdvice, allowCpuAdvice);
        }
        boolean otherBackend = b != null && !b.equals(latched.backend());
        // the opt-in is for a GPU build that finds no GPU: CPU natives and Metal's, which no GPU check refuses
        // (GpuCheck#checked), run the same with it or without
        boolean otherCpu = allowCpu != null && allowCpu != latched.allowCpu()
                && !"cpu".equals(latched.backend()) && !"metal".equals(latched.backend());
        if (!otherBackend && !otherCpu) return latched;
        throw new IllegalStateException("This JVM already runs " + describe(latched.backend(), latched.allowCpu())
                + "; " + source + " asks for " + describe(b != null ? b : latched.backend(),
                        allowCpu != null ? allowCpu : latched.allowCpu())
                + ". Natives load once per JVM: start the server in its own JVM, or set the same backend"
                + (otherCpu ? " and allow-cpu." : "."));
    }

    private Choice settings(String libraryAdvice, String allowCpuAdvice) {
        String b = normal(requestedBackend.get());
        return new Choice(b, b != null, allowCpu.getAsBoolean(), libraryAdvice, allowCpuAdvice);
    }

    private static String normal(String backend) {
        return backend == null || backend.isBlank() ? null : backend.trim().toLowerCase(Locale.ROOT);
    }

    private static String describe(String backend, boolean allowCpu) {
        return (backend != null ? backend + " natives" : "natives of no backend it knows (found by fornax.library.path "
                + "or the like)") + " (allow-cpu " + allowCpu + ")";
    }
}
