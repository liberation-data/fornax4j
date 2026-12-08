package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.llama.Devices;

import java.io.File;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class InfoTest {
    @Test
    void theNativesJarsLeaveOutTheNativesPomJBangPutsOnTheClasspath() {
        String m2 = "/home/u/.m2/repository/org/fornax4j/";
        String classpath = String.join(File.pathSeparator,
                m2 + "fornax-cli/0.2.0/fornax-cli-0.2.0.jar",
                m2 + "fornax-natives/0.2.0/fornax-natives-0.2.0.pom",
                m2 + "fornax-natives-linux-x86_64-vulkan/0.2.0/fornax-natives-linux-x86_64-vulkan-0.2.0.jar");
        assertEquals(List.of("fornax-natives-linux-x86_64-vulkan-0.2.0.jar"), Info.nativesJars(classpath));
    }

    /** With the library loaded, the Backend line names each device, one a line, in ggml's order. */
    @Test
    void theBackendLineNamesTheDevices() {
        var gpu = new Devices.Device("Vulkan0", "AMD Radeon 8060S Graphics", "Vulkan", Devices.Type.INTEGRATED_GPU,
                Optional.of(new Devices.Driver("radv", "Mesa 26.2.8")), 96_000_000_000L, 90_000_000_000L);
        var cpu = new Devices.Device("CPU", "AMD RYZEN AI MAX+ 395", "CPU", Devices.Type.CPU, Optional.empty(), 128_000_000_000L, 1);
        assertEquals("AMD Radeon 8060S Graphics (Vulkan, radv Mesa 26.2.8, 96 GB)\n          AMD RYZEN AI MAX+ 395 (CPU, 128 GB)",
                Info.backend("vulkan (from the folder name linux-x86_64-vulkan)", () -> List.of(gpu, cpu)));
    }

    /** Without libraries the Backend line is what it was: told from a folder or jar name, or unknown. */
    @Test
    void withoutLibrariesTheBackendLineIsTheFallback() {
        assertEquals("unknown (no libraries found)", Info.backend("unknown (no libraries found)", null));
    }

    /** A library that can't list its devices keeps the fallback and says why. */
    @Test
    void aListingThatFailsKeepsTheFallbackAndSaysWhy() {
        assertEquals("vulkan (from the folder name linux-x86_64-vulkan)\n          its devices can't be listed: the engine library can't be loaded: x",
                Info.backend("vulkan (from the folder name linux-x86_64-vulkan)",
                        () -> { throw new IllegalStateException("the engine library can't be loaded: x"); }));
    }
}
