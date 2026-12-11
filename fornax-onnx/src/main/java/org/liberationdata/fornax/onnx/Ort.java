package org.liberationdata.fornax.onnx;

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
import org.liberationdata.fornax.NativeLibrary;

/**
 * ONNX Runtime's C API through FFM: the library, its function table, and its status handling. Package-private; the
 * public face is {@link OrtSession}.
 *
 * <p>The C API is one table of function pointers ({@code OrtApi}), reached through {@code OrtGetApiBase()->GetApi}.
 * The slots below were checked, all 42, against {@code include/onnxruntime/core/session/onnxruntime_c_api.h} at two
 * commits of intel/onnxruntime (Microsoft's repository has been unavailable on GitHub since November 2026; Intel's
 * fork keeps its history):
 * <ul>
 *   <li>53211cd33520871e43a346cef69fcfd408f54429 (10 August 2026): the header's last change before "Bump ORT
 *       Version to 1.30", so 1.29's API ({@code ORT_API_VERSION 29}, 425 entries);</li>
 *   <li>63163cb01727a5ed0c954f970f942848e860e682 (2 December 2026): {@code ORT_API_VERSION 33}, the same slots.</li>
 * </ul>
 * {@link #load} checks the library's version, so a library older than 1.29 is refused, not called at a wrong slot.
 */
final class Ort {

    /** The API version the binding asks for: the oldest whose table has every slot below. */
    static final int API_VERSION = 29;

    /** The library's name, as {@link NativeLibrary#locate} and the memory check take it. */
    static final String LIBRARY = "onnxruntime";

    // Slots in OrtApi, from onnxruntime_c_api.h.
    static final int CREATE_STATUS = 0, GET_ERROR_CODE = 1, GET_ERROR_MESSAGE = 2, CREATE_ENV = 3, DISABLE_TELEMETRY_EVENTS = 6,
            CREATE_SESSION_FROM_ARRAY = 8, RUN = 9, CREATE_SESSION_OPTIONS = 10,
            SET_SESSION_GRAPH_OPTIMIZATION_LEVEL = 23, SET_INTRA_OP_NUM_THREADS = 24,
            SESSION_GET_INPUT_COUNT = 30, SESSION_GET_OUTPUT_COUNT = 31,
            SESSION_GET_INPUT_TYPE_INFO = 33, SESSION_GET_OUTPUT_TYPE_INFO = 34,
            SESSION_GET_INPUT_NAME = 36, SESSION_GET_OUTPUT_NAME = 37, CREATE_RUN_OPTIONS = 39,
            RUN_OPTIONS_SET_TERMINATE = 46, CREATE_TENSOR_WITH_DATA_AS_ORT_VALUE = 49, IS_TENSOR = 50,
            GET_TENSOR_MUTABLE_DATA = 51, CAST_TYPE_INFO_TO_TENSOR_INFO = 55, GET_TENSOR_ELEMENT_TYPE = 60,
            GET_DIMENSIONS_COUNT = 61, GET_DIMENSIONS = 62, GET_SYMBOLIC_DIMENSIONS = 63,
            GET_TENSOR_SHAPE_ELEMENT_COUNT = 64, GET_TENSOR_TYPE_AND_SHAPE = 65, CREATE_CPU_MEMORY_INFO = 69,
            ALLOCATOR_FREE = 76, GET_ALLOCATOR_WITH_DEFAULT_OPTIONS = 78,
            RELEASE_ENV = 92, RELEASE_STATUS = 93, RELEASE_MEMORY_INFO = 94, RELEASE_SESSION = 95,
            RELEASE_VALUE = 96, RELEASE_RUN_OPTIONS = 97, RELEASE_TYPE_INFO = 98,
            RELEASE_TENSOR_TYPE_AND_SHAPE_INFO = 99, RELEASE_SESSION_OPTIONS = 100,
            ADD_SESSION_CONFIG_ENTRY = 130, ADD_INITIALIZER = 150, ADD_EXTERNAL_INITIALIZERS_FROM_FILES_IN_MEMORY = 279;

    private static final Linker LINKER = Linker.nativeLinker();

    final String version;
    private final MemorySegment api;
    // Made here, not on first use: one Ort is shared by every session, and check runs on any thread.
    private final MethodHandle errorCode, errorMessage, releaseStatus;

    private Ort(String version, MemorySegment api) {
        this.version = version;
        this.api = api;
        errorCode = fn(GET_ERROR_CODE, FunctionDescriptor.of(JAVA_INT, ADDRESS));
        errorMessage = fn(GET_ERROR_MESSAGE, FunctionDescriptor.of(ADDRESS, ADDRESS));
        releaseStatus = release(RELEASE_STATUS);
    }

    private static Ort shared;

    /**
     * The library {@link NativeLibrary#find} finds as {@value #LIBRARY} ({@code -Dfornax.onnxruntime.lib}, a directory
     * in {@code fornax.library.path}, or a {@code fornax-onnxruntime-<os>-<arch>} natives jar), loaded once for the
     * process. Found as other engines' libraries are, so that {@link org.liberationdata.fornax.MemoryCheck} finds it
     * too. A worker JVM is given every {@code -Dfornax.*} property and the same class path, so it loads the same one.
     */
    static synchronized Ort shared() {
        if (shared == null) shared = load(NativeLibrary.find(LIBRARY));
        return shared;
    }

    /** What {@link #unavailable} found: null until it is asked, then the empty string for a library that loaded. */
    private static String why;

    /**
     * Why the library can't run here, or null where it loads ({@link #shared}): not found, or found but refused (older
     * than the binding's API, or not a library this platform opens). Asked once for the process, as a server asks at
     * each request for it and a library found later would need the process started again anyway: the library a process
     * loads is the one it keeps.
     */
    static synchronized String unavailable() {
        if (why == null) {
            try {
                shared();
                why = "";
            } catch (UnsatisfiedLinkError | RuntimeException e) {   // not found; or refused, or lacking OrtGetApiBase
                why = String.valueOf(e.getMessage());
            }
        }
        return why.isEmpty() ? null : why;
    }

    /** Loads the library at {@code library}, which stays loaded for the life of the process. */
    static Ort load(Path library) {
        NativeLibrary.applyTunables();   // ORT_DISABLE_TELEMETRY must be set before the library initialises
        var lookup = SymbolLookup.libraryLookup(library, Arena.global());
        var getApiBase = LINKER.downcallHandle(lookup.find("OrtGetApiBase").orElseThrow(), FunctionDescriptor.of(ADDRESS));
        try {
            var base = ((MemorySegment) getApiBase.invokeExact()).reinterpret(2 * ADDRESS.byteSize());
            var getVersion = LINKER.downcallHandle(base.get(ADDRESS, ADDRESS.byteSize()), FunctionDescriptor.of(ADDRESS));
            String version = NativeLibrary.string((MemorySegment) getVersion.invokeExact());
            if (!atLeast(version, 1, API_VERSION)) {
                throw new IllegalStateException("ONNX Runtime " + version + " is older than 1." + API_VERSION);
            }
            var getApi = LINKER.downcallHandle(base.get(ADDRESS, 0), FunctionDescriptor.of(ADDRESS, JAVA_INT));
            var api = (MemorySegment) getApi.invokeExact(API_VERSION);
            if (api.equals(MemorySegment.NULL)) {
                throw new IllegalStateException("ONNX Runtime " + version + " doesn't offer API version " + API_VERSION);
            }
            return new Ort(version, api.reinterpret((ADD_EXTERNAL_INITIALIZERS_FROM_FILES_IN_MEMORY + 1) * ADDRESS.byteSize()));
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    static boolean atLeast(String version, int major, int minor) {
        String[] parts = version.split("\\.");
        try {
            int ma = Integer.parseInt(parts[0]);
            int mi = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            return ma > major || (ma == major && mi >= minor);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** A downcall to the function in {@code slot}. Handles are cheap to make; callers keep the ones they use. */
    MethodHandle fn(int slot, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(api.get(ADDRESS, (long) slot * ADDRESS.byteSize()), descriptor);
    }

    /** A function returning {@code OrtStatus*}, with these argument layouts. */
    MethodHandle status(int slot, java.lang.foreign.MemoryLayout... args) {
        return fn(slot, FunctionDescriptor.of(ADDRESS, args));
    }

    /** A {@code void Release*(T*)}. */
    MethodHandle release(int slot) {
        return fn(slot, FunctionDescriptor.ofVoid(ADDRESS));
    }

    /**
     * Throws {@link RuntimeFailure} if {@code status} isn't null, after releasing it. The message is ORT's own text,
     * which describes the model and the call; it can quote names from the model, so callers that answer requests
     * keep it to their logs.
     */
    void check(MemorySegment status) {
        if (status.equals(MemorySegment.NULL)) return;
        try {
            int code;
            String message;
            try {
                code = (int) errorCode.invokeExact(status);
                message = NativeLibrary.string((MemorySegment) errorMessage.invokeExact(status));
            } finally {
                releaseStatus.invokeExact(status);
            }
            throw new RuntimeFailure(code, message);
        } catch (RuntimeFailure e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    static final java.lang.foreign.ValueLayout SIZE_T = JAVA_LONG;
}
