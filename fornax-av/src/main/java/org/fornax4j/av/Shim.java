package org.fornax4j.av;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.List;
import org.fornax4j.NativeLibrary;

/**
 * libfornax_av's C ABI (native/ffmpeg/fornax_av.h) through FFM, loaded once per worker process. Only the worker loads
 * it: {@link AvService} refuses to run anywhere else.
 */
final class Shim {
    /** FORNAX_AV_ABI: the library's must be this. */
    static final int ABI = 1;
    static final int E_UNSUPPORTED = -1, E_CORRUPT = -2, E_INTERRUPTED = -3, E_NOMEM = -4, E_INPUT = -5, E_INTERNAL = -6, E_ARGUMENT = -7;

    static final FunctionDescriptor READ = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT);
    static final FunctionDescriptor SEEK = FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_LONG, JAVA_INT);
    static final FunctionDescriptor INTERRUPT = FunctionDescriptor.of(JAVA_INT, ADDRESS);

    private static final Linker LINKER = Linker.nativeLinker();
    private static Shim loaded;

    final Path folder;
    final MethodHandle lastError, limitMemory, landlockAbi, landlock, windowsConfine, open, container, codec, channels, sampleRate,
            durationUs, output, outputRate, outputChannels, next, close;

    private Shim(Path folder, SymbolLookup lib) {
        this.folder = folder;
        lastError = fn(lib, "fornax_av_last_error", FunctionDescriptor.of(ADDRESS));
        limitMemory = fn(lib, "fornax_av_limit_memory", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG));
        landlockAbi = fn(lib, "fornax_av_landlock_abi", FunctionDescriptor.of(JAVA_INT));
        landlock = fn(lib, "fornax_av_landlock", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT));
        windowsConfine = fn(lib, "fornax_av_windows_confine", FunctionDescriptor.of(JAVA_INT, JAVA_LONG));
        open = fn(lib, "fornax_av_open", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        container = fn(lib, "fornax_av_container", FunctionDescriptor.of(ADDRESS, ADDRESS));
        codec = fn(lib, "fornax_av_codec", FunctionDescriptor.of(ADDRESS, ADDRESS));
        channels = fn(lib, "fornax_av_channels", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        sampleRate = fn(lib, "fornax_av_sample_rate", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        durationUs = fn(lib, "fornax_av_duration_us", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
        output = fn(lib, "fornax_av_output", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT));
        outputRate = fn(lib, "fornax_av_output_rate", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        outputChannels = fn(lib, "fornax_av_output_channels", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        next = fn(lib, "fornax_av_next", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        close = fn(lib, "fornax_av_close", FunctionDescriptor.ofVoid(ADDRESS));
    }

    private static MethodHandle fn(SymbolLookup lib, String name, FunctionDescriptor d) {
        return LINKER.downcallHandle(lib.find(name).orElseThrow(() -> new UnsatisfiedLinkError("libfornax_av has no " + name)), d);
    }

    /**
     * ffmpeg's libraries and the shim ({@link FfmpegNatives#folder}), loaded in dependency order (avutil, swresample,
     * avcodec, avformat, then the shim), so that on Windows each finds the ones it needs already loaded; then the shim's
     * ABI and the libraries' major versions are checked.
     *
     * @throws UnsatisfiedLinkError when they aren't there, or are of other versions than the shim was built for
     */
    static synchronized Shim load() {
        if (loaded != null) return loaded;
        Path dir = FfmpegNatives.folder();
        for (String name : FfmpegNatives.LIBRARIES) SymbolLookup.libraryLookup(FfmpegNatives.library(dir, name), Arena.global());
        SymbolLookup lib = SymbolLookup.libraryLookup(FfmpegNatives.shim(dir), Arena.global());
        try {
            int abi = (int) fn(lib, "fornax_av_abi", FunctionDescriptor.of(JAVA_INT)).invokeExact();
            if (abi != ABI) throw new UnsatisfiedLinkError("libfornax_av in " + dir + " has ABI " + abi + ", and this fornax-av needs " + ABI
                    + ": use the fornax-ffmpeg jar of this fornax-av's release");
            Shim s = new Shim(dir, lib);
            if ((int) fn(lib, "fornax_av_check_versions", FunctionDescriptor.of(JAVA_INT)).invokeExact() != 0)
                throw new UnsatisfiedLinkError("the ffmpeg libraries in " + dir + " don't match libfornax_av: " + s.lastError());
            loaded = s;
            return s;
        } catch (UnsatisfiedLinkError | RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    /** This thread's error text for the shim's last failing call. */
    String lastError() {
        try {
            return NativeLibrary.string(((MemorySegment) lastError.invokeExact()).reinterpret(4096));
        } catch (Throwable t) {
            return "(no detail)";
        }
    }

    /** NUL-terminated strings, and an array of their addresses, in arena. */
    static MemorySegment strings(Arena arena, List<String> list) {
        MemorySegment a = arena.allocate(ADDRESS, Math.max(1, list.size()));
        for (int i = 0; i < list.size(); i++) a.setAtIndex(ADDRESS, i, arena.allocateFrom(list.get(i)));
        return a;
    }
}
