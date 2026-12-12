package org.fornax4j;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Which of this JVM's environment variables a {@link Worker} is given. A list of what passes rather than of what doesn't:
 * nobody can list the names an app's secrets go by. What a service needs beside these goes in
 * {@link Worker.Options#withEnvironment}.
 */
final class WorkerEnvironment {
    private static final Set<String> NAMES = Set.of(
            // the system's: programs, home, temporary files, locale
            "PATH", "HOME", "USER", "LOGNAME", "SHELL", "TMPDIR", "TMP", "TEMP", "LANG", "LANGUAGE", "TZ", "TZDIR", "JAVA_HOME",
            "LD_LIBRARY_PATH", "LD_PRELOAD", "DYLD_LIBRARY_PATH", "DYLD_FALLBACK_LIBRARY_PATH", "DYLD_FRAMEWORK_PATH",
            // Mesa's device selection orders the GPUs by the display: a worker must number them as this JVM does
            "DISPLAY", "WAYLAND_DISPLAY", "XAUTHORITY", "DRI_PRIME", "NODEVICE_SELECT",
            // Windows
            "SYSTEMROOT", "SYSTEMDRIVE", "WINDIR", "COMSPEC", "PATHEXT", "OS", "USERPROFILE", "USERNAME", "HOMEDRIVE", "HOMEPATH",
            "APPDATA", "LOCALAPPDATA", "PROGRAMDATA", "ALLUSERSPROFILE", "PUBLIC", "PROGRAMFILES", "PROGRAMFILES(X86)", "PROGRAMW6432",
            "COMMONPROGRAMFILES", "COMMONPROGRAMFILES(X86)", "COMMONPROGRAMW6432", "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE",
            "PROCESSOR_IDENTIFIER", "PROCESSOR_LEVEL", "PROCESSOR_REVISION",
            // Fornax's own, by name: an API key and the Studio's secret are FORNAX_ variables too. Not
            // FORNAX_ISOLATION: a worker loads its models in its own process, whatever its parent does
            "FORNAX_ACESTEP_VAE_CHUNK", "FORNAX_ALLOW_CPU", "FORNAX_BACKEND", "FORNAX_CACHE_DIR", "FORNAX_LIBRARY_PATH",
            "FORNAX_MODEL_DIRS", "FORNAX_VERBOSE",
            // where models are, and not the token to get them with
            "HF_HOME", "HF_HUB_CACHE", "HF_HUB_OFFLINE", "HF_ENDPOINT", "TORNADOVM_HOME");

    /** Families of settings too big to name: the drivers', the engines' and their thread pools'. */
    private static final List<String> FAMILIES = List.of("LC_", "XDG_",
            "VK_", "VULKAN_", "DISABLE_LAYER_", "ENABLE_LAYER_", "MESA_", "GALLIUM_", "LIBGL_", "EGL_", "RADV_", "ACO_", "AMDVLK_", "ANV_", "INTEL_", "NVK_", "AMD_", "AMDGPU_", "HSA_", "ROCR_", "ROCM_", "ROC_", "HIP_", "ROCBLAS_", "TENSILE_",
            "GPU_", "CUDA_", "NVIDIA_", "__GL_", "__NV_", "__VK_", "METAL_", "MTL_", "OCL_", "ZE_", "ONEAPI_", "SYCL_",
            "GGML_", "LLAMA_", "MTMD_", "STEMS_", "OMP_", "GOMP_", "KMP_", "MKL_", "OPENBLAS_", "MALLOC_",
            "ASAN_", "LSAN_", "TSAN_", "UBSAN_");

    /** What says that a family's variable is a secret all the same: NVIDIA_API_KEY, LLAMA_API_KEY. */
    private static final List<String> SECRET = List.of("KEY", "TOKEN", "SECRET", "PASS", "CRED", "AUTH");

    /** What sets a JVM's options from outside. An operator may count on it, and it is also where agents and secrets go. */
    private static final List<String> JVM_OPTIONS = List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS");
    private static final AtomicBoolean WARNED = new AtomicBoolean();

    /** Says, once, that what sets this JVM's options doesn't set the worker's: the names only. */
    static void warn(Set<String> here, Set<String> passed) {
        String m = message(here, passed);
        if (m != null && WARNED.compareAndSet(false, true)) System.getLogger(Worker.class.getName()).log(System.Logger.Level.WARNING, m);
    }

    /** What to say, or null for nothing. */
    static String message(Set<String> here, Set<String> passed) {
        List<String> dropped = JVM_OPTIONS.stream().filter(n -> here.contains(n) && !passed.contains(n)).toList();
        return dropped.isEmpty() ? null : String.join(" and ", dropped) + (dropped.size() > 1 ? " are" : " is") + " set, and Fornax's worker processes aren't given " + (dropped.size() > 1 ? "them" : "it") + ". Pass their JVM"
                + " options with Worker.Options.withJvmArgs, or the variables with withEnvironment.";
    }

    /** Whether the worker is given the variable. Windows' names have no case. */
    static boolean passes(String name) {
        String os = System.getProperty("os.name");
        return passes(name, os.startsWith("Windows"), os.startsWith("Mac"));
    }

    static boolean passes(String name, boolean windows) { return passes(name, windows, false); }

    static boolean passes(String name, boolean windows, boolean mac) {
        String n = windows ? name.toUpperCase(Locale.ROOT) : name;
        if (NAMES.contains(n)) return true;
        // macOS sets it in each process, the worker's too: the user id and text encoding. That name only, and not elsewhere
        if (mac && n.equals("__CF_USER_TEXT_ENCODING")) return true;
        return FAMILIES.stream().anyMatch(n::startsWith) && SECRET.stream().noneMatch(n.toUpperCase(Locale.ROOT)::contains);
    }

    private WorkerEnvironment() {}
}
