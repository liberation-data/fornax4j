package org.fornax4j.llama;

import org.junit.jupiter.api.Test;
import org.fornax4j.Wire;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The devices, as the engine's JSON gives them ({@code fornax_llama_devices}) and as people read them; and the CPU
 * build's own list, read through the library when it is built.
 */
class DevicesTest {
    static final String VULKAN = """
            [{"name": "Vulkan0", "description": "AMD Radeon 8060S Graphics (RADV GFX1151)", "backend": "Vulkan", "type": "igpu",
              "memory_total": 96000000000, "memory_free": 90000000000, "driver": {"name": "radv", "info": "Mesa 26.2.8"}},
             {"name": "CPU", "description": "AMD RYZEN AI MAX+ 395 w/ Radeon 8060S", "backend": "CPU", "type": "cpu",
              "memory_total": 128000000000, "memory_free": 100000000000}]""";

    @Test
    void theEnginesJsonIsReadIntoDevices() {
        List<Devices.Device> d = Devices.parse(VULKAN);
        assertEquals(2, d.size());
        assertEquals(new Devices.Device("Vulkan0", "AMD Radeon 8060S Graphics (RADV GFX1151)", "Vulkan",
                Devices.Type.INTEGRATED_GPU, Optional.of(new Devices.Driver("radv", "Mesa 26.2.8")), 96_000_000_000L,
                90_000_000_000L), d.get(0));
        assertEquals(Optional.empty(), d.get(1).driver(), "none given: none guessed");
        assertEquals(Devices.Type.CPU, d.get(1).type());
    }

    @Test
    void aLabelNamesTheDeviceItsBackendDriverAndMemory() {
        List<Devices.Device> d = Devices.parse(VULKAN);
        assertEquals("AMD Radeon 8060S Graphics (RADV GFX1151) (Vulkan, radv Mesa 26.2.8, 96 GB)", d.get(0).label());
        assertEquals("AMD RYZEN AI MAX+ 395 w/ Radeon 8060S (CPU, 128 GB)", d.get(1).label());
        assertEquals(d.get(0).label(), d.get(0).label(true));
    }

    @Test
    void aLabelWithoutMemoryNamesTheDeviceItsBackendAndDriverAlone() {
        List<Devices.Device> d = Devices.parse(VULKAN);
        assertEquals("AMD Radeon 8060S Graphics (RADV GFX1151) (Vulkan, radv Mesa 26.2.8)", d.get(0).label(false));
        assertEquals("AMD RYZEN AI MAX+ 395 w/ Radeon 8060S (CPU)", d.get(1).label(false));
    }

    @Test
    void aDeviceWithNoMemoryOrDescriptionIsLabelledByWhatItHas() {
        var blas = new Devices.Device("BLAS", "", "BLAS", Devices.Type.ACCELERATOR, Optional.empty(), 0, 0);
        assertEquals("BLAS (BLAS)", blas.label());
        assertEquals("radv", new Devices.Driver("radv", "").label());
    }

    @Test
    void ggmlsRegistryNamesAreFornaxsBackends() {
        assertEquals("Metal", Devices.backend("MTL"));
        assertEquals("HIP", Devices.backend("ROCm"));
        assertEquals("CUDA", Devices.backend("CUDA"));
        assertEquals("Vulkan", Devices.backend("Vulkan"));
        List<Devices.Device> d = Devices.parse("""
                [{"name": "MTL0", "description": "Apple M4 Max", "backend": "MTL", "type": "igpu", "memory_total": 1, "memory_free": 1},
                 {"name": "ROCm0", "description": "Radeon", "backend": "ROCm", "type": "gpu", "memory_total": 1, "memory_free": 1},
                 {"name": "X", "description": "x", "backend": "X", "type": "meta", "memory_total": 0, "memory_free": 0}]""");
        assertEquals(List.of("Metal", "HIP", "X"), d.stream().map(Devices.Device::backend).toList());
        assertEquals(List.of(Devices.Type.INTEGRATED_GPU, Devices.Type.GPU, Devices.Type.OTHER), d.stream().map(Devices.Device::type).toList());
    }

    @Test
    void missingAndUnknownFieldsAreReadAsAbsentNotFailures() {
        List<Devices.Device> d = Devices.parse("""
                [{"name": " X ", "future_field": [1], "driver": null, "memory_total": -5},
                 {"name": "Vulkan1", "driver": {"name": "radv"}}]""");
        assertEquals(new Devices.Device("X", "", "", Devices.Type.OTHER, Optional.empty(), -5, 0), d.get(0));
        assertEquals("X ()", d.get(0).label(), "no negative memory shown");
        assertEquals(Optional.of(new Devices.Driver("radv", "")), d.get(1).driver());
        assertEquals(List.of(), Devices.parse("[]"));
    }

    @Test
    void jsonThatIsNoDeviceListIsRefused() {
        assertThrows(IllegalStateException.class, () -> Devices.parse("{}"));
        assertThrows(IllegalStateException.class, () -> Devices.parse("[1]"));
    }

    @Test
    void aLibraryThatCantBeLoadedSaysSo() {
        var x = assertThrows(IllegalStateException.class,
                () -> Devices.json(() -> { throw new UnsatisfiedLinkError("no libfornax_llama.so"); }));
        assertEquals("the engine library can't be loaded: no libfornax_llama.so", x.getMessage());
    }

    /**
     * Through the built library (any backend: the CPU build's lists the CPU alone), in this JVM and through
     * HeaderService as the helper runs it: ggml always lists the CPU, with its memory, and gives it no driver. Listing
     * starts the backends, and loads no model.
     */
    @Test
    void theBuiltLibraryListsTheCpu() {
        Path lib = Path.of(System.getProperty("fornax.library.path", "."), System.mapLibraryName("fornax_llama"));
        assumeTrue(Files.exists(lib), "not built: " + lib);
        List<Devices.Device> devices = Devices.list();
        Devices.Device cpu = devices.stream().filter(d -> d.type() == Devices.Type.CPU).findFirst().orElseThrow(() -> new AssertionError(devices));
        assertEquals("CPU", cpu.backend());
        assertTrue(cpu.totalBytes() > 0 && cpu.freeBytes() > 0 && cpu.freeBytes() <= cpu.totalBytes(), cpu.toString());
        assertEquals(Optional.empty(), cpu.driver());
        assertFalse(cpu.description().isBlank(), cpu.toString());
        assertTrue(ChatTemplates.backendStarted(), "listing starts the backends");
        String viaService = new Wire.In(new HeaderService(new byte[0]).call("devices", new byte[0], null, e -> {})).string();
        assertEquals(devices.stream().map(Devices.Device::name).toList(),
                Devices.parse(viaService).stream().map(Devices.Device::name).toList());
    }
}
