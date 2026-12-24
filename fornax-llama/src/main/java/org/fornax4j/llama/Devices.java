package org.fornax4j.llama;

import org.fornax4j.Isolation;
import org.fornax4j.NativeLibrary;
import org.fornax4j.Once;
import org.fornax4j.internal.Sizes;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * The devices llama.cpp would run a model on, as ggml's device registry lists them, without loading a model: each one's
 * name, backend, type and memory, and its driver where the backend can say. What {@code fornax info} and the Fornax4j
 * Server's {@code /health} show, so that an operator can see which GPU a model will run on.
 *
 * <pre>{@code
 * for (Devices.Device d : Devices.list()) System.out.println(d.label());
 * // AMD Radeon 8060S Graphics (RADV STRIX_HALO) (Vulkan, radv Mesa 26.2.8, 70 GB)
 * // AMD RYZEN AI MAX+ 395 w/ Radeon 8060S (CPU, 130 GB)
 * }</pre>
 */
public final class Devices {
    private Devices() {}

    /** What kind of device it is, as ggml says ({@code ggml_backend_dev_type}). */
    public enum Type {
        /** The CPU, with system memory. */
        CPU,
        /** A GPU with memory of its own. */
        GPU,
        /** A GPU that uses system memory (an APU, Apple silicon, Strix Halo). */
        INTEGRATED_GPU,
        /** An accelerator that works beside the CPU (BLAS, AMX). */
        ACCELERATOR,
        /** One ggml names otherwise: a device that wraps others, or one this version doesn't know. */
        OTHER;

        /** The engine's word for it: {@code cpu}, {@code gpu}, {@code igpu}, {@code accel}; anything else is OTHER. */
        static Type of(String word) {
            return switch (word == null ? "" : word) {
                case "cpu" -> CPU;
                case "gpu" -> GPU;
                case "igpu" -> INTEGRATED_GPU;
                case "accel" -> ACCELERATOR;
                default -> OTHER;
            };
        }
    }

    /**
     * A device's driver, as the driver itself says: for Vulkan, {@code VkPhysicalDeviceDriverProperties}'
     * {@code driverName} and {@code driverInfo} ({@code radv} and {@code Mesa 26.2.8}).
     */
    public record Driver(String name, String info) {
        public Driver {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(info, "info");
        }

        /** Its name and version together: {@code radv Mesa 26.2.8}. */
        public String label() { return info.isBlank() ? name : name + " " + info; }
    }

    /**
     * One device.
     *
     * @param name        ggml's name for it: {@code Vulkan0}, {@code MTL0}, {@code ROCm0}, {@code CPU}
     * @param description what the device calls itself: its GPU's name, or the CPU's
     * @param backend     the backend that runs on it: {@code Vulkan}, {@code Metal}, {@code HIP}, {@code CUDA}, {@code CPU},
     *                    or another ggml names ({@code BLAS})
     * @param type        what kind of device it is
     * @param driver      its driver, where the backend can say (Vulkan's); empty, never guessed, where it can't
     * @param totalBytes  its memory, as its backend reports it (an integrated GPU's is the system memory it may use)
     * @param freeBytes   how much of it is free now, as its backend says: a GPU's from its driver (Vulkan's memory
     *                    budget); ggml takes all of the CPU's as free, but on Windows
     */
    public record Device(String name, String description, String backend, Type type, Optional<Driver> driver,
                         long totalBytes, long freeBytes) {
        public Device {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(backend, "backend");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(driver, "driver");
        }

        /**
         * One line for people: what it is, its backend, its driver where known, and its memory, as
         * {@code AMD Radeon 8060S Graphics (Vulkan, radv Mesa 26.2.8, 96 GB)}. A device that reports no memory has none
         * shown.
         */
        public String label() { return label(true); }

        /**
         * {@link #label()}, with its memory or without it, as {@code AMD Radeon 8060S Graphics (Vulkan, radv Mesa
         * 26.2.8)}: for one shown to someone who may not see how much memory the device has.
         */
        public String label(boolean withMemory) {
            StringBuilder s = new StringBuilder(description.isBlank() ? name : description).append(" (").append(backend);
            driver.ifPresent(d -> s.append(", ").append(d.label()));
            if (withMemory && totalBytes > 0) s.append(", ").append(Sizes.bytes(totalBytes));
            return s.append(')').toString();
        }
    }

    /**
     * The devices, in ggml's order, read where {@code fornax.isolation} says engines run: in this JVM, or with
     * {@code process} in the helper process that reads GGUF headers ({@link HeaderReader}), so that this JVM doesn't
     * start a GPU runtime. Either way it starts ggml's backends, a GPU's runtime among them, as loading a model would,
     * but loads no model and allocates no buffer on a device (a CUDA or HIP build does make each GPU's context, to read
     * its free memory). The memory is read again on each call; ggml lists the CPU
     * whatever the build, so the list is never empty.
     *
     * @throws IllegalStateException if the engine library can't be loaded, or ggml can't list its devices, saying why
     */
    public static List<Device> list() {
        return parse(Isolation.configured() == Isolation.PROCESS ? HeaderReader.SHARED.devices() : json(Engine::unchecked));
    }

    /**
     * The engine's JSON of the devices ({@code fornax_llama_devices}), through {@code engine}.
     * @throws IllegalStateException if the library can't be loaded, or the engine fails
     */
    static String json(java.util.function.Supplier<Engine> engine) {
        Engine e;
        try { e = engine.get(); }
        catch (LinkageError le) { throw new IllegalStateException(ChatTemplates.noLibrary(le), le); }
        return e.devices();
    }

    /** The devices in the engine's JSON ({@code fornax_llama.h}'s {@code fornax_llama_devices}). */
    static List<Device> parse(String json) {
        if (!(Json.parse(json) instanceof List<?> list)) throw new IllegalStateException("the engine's device list isn't a list: " + json);
        List<Device> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> d)) throw new IllegalStateException("a device that isn't an object: " + json);
            Optional<Driver> driver = d.get("driver") instanceof Map<?, ?> v
                    ? Optional.of(new Driver(text(v.get("name")), text(v.get("info")))) : Optional.empty();
            out.add(new Device(text(d.get("name")), text(d.get("description")), backend(text(d.get("backend"))),
                    Type.of(text(d.get("type"))), driver, bytes(d.get("memory_total")), bytes(d.get("memory_free"))));
        }
        return List.copyOf(out);
    }

    /**
     * The backend as Fornax4j names it elsewhere ({@code native/build.sh}'s backends, {@link NativeLibrary#gpuRuntime}):
     * ggml's registry calls Metal {@code MTL} and HIP {@code ROCm}; the rest are as ggml names them.
     */
    static String backend(String registry) {
        return switch (registry) {
            case "MTL" -> "Metal";
            case "ROCm" -> "HIP";
            default -> registry;
        };
    }

    private static String text(Object o) { return o instanceof String s ? s.strip() : ""; }

    private static long bytes(Object o) { return o instanceof Number n ? n.longValue() : 0; }

    /** The engine's function, over the library opened as {@link #unchecked()} opens it. */
    static final class Engine {
        private final MethodHandle devices;
        private final MethodHandle lastError;
        private final MethodHandle free;

        private Engine(NativeLibrary lib) {
            devices = lib.function("fornax_llama_devices", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            lastError = lib.function("fornax_llama_last_error", FunctionDescriptor.of(ADDRESS));
            free = lib.function("fornax_llama_free", FunctionDescriptor.ofVoid(ADDRESS));
        }

        /** Opened on first use; a failure isn't kept, so the next use tries again. */
        private static final Once<Engine> UNCHECKED = new Once<>(() -> new Engine(NativeLibrary.loadWithoutGpuCheck("fornax_llama")));

        /**
         * Over the library opened without its GPU check ({@link NativeLibrary#loadWithoutGpuCheck}): listing the
         * devices runs no model, and on a GPU build where the check would refuse (no GPU found), what ggml lists says
         * so better than the refusal would. A model loaded after still runs the check.
         *
         * @throws LinkageError if the library can't be loaded
         */
        static Engine unchecked() { return UNCHECKED.get(); }

        String devices() {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment out = a.allocate(ADDRESS);
                int rc = (int) devices.invokeExact(out);
                if (rc != 0) throw new IllegalStateException(NativeLibrary.string((MemorySegment) lastError.invokeExact()));
                MemorySegment json = out.get(ADDRESS, 0);
                try { return NativeLibrary.string(json); }
                finally { free.invokeExact(json); }
            } catch (RuntimeException | Error e) { throw e; } catch (Throwable t) { throw new RuntimeException(t); }
        }
    }
}
