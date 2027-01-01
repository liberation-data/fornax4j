package org.fornax4j;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NativeLibraryTunablesTest {
    @Test
    void setsADefaultThatNativeCodeSees() {
        NativeLibrary.Tunables.setDefault("FORNAX_TEST_TUNABLE", "8");
        assertEquals("8", NativeLibrary.Tunables.nativeEnv("FORNAX_TEST_TUNABLE"));
    }

    @Test
    void turnsGpuGraphsOffUnlessAsked() {
        NativeLibrary.Tunables.apply();
        String expected = System.getenv("GGML_CUDA_DISABLE_GRAPHS") != null ? System.getenv("GGML_CUDA_DISABLE_GRAPHS") : "1";
        assertEquals(expected, NativeLibrary.Tunables.nativeEnv("GGML_CUDA_DISABLE_GRAPHS"));
    }

    @Test
    void passesVulkanNodesPerSubmitOn() {
        Properties p = new Properties();
        p.setProperty("fornax.vulkan.maxNodesPerSubmit", "8");
        NativeLibrary.Tunables.apply(p);
        String expected = System.getenv("GGML_VK_MAX_NODES_PER_SUBMIT") != null ? System.getenv("GGML_VK_MAX_NODES_PER_SUBMIT") : "8";
        assertEquals(expected, NativeLibrary.Tunables.nativeEnv("GGML_VK_MAX_NODES_PER_SUBMIT"));
    }

    @Test
    void passesTheVulkanSubmitBudgetOn() {
        Properties p = new Properties();
        p.setProperty("fornax.gpu.submitBudgetMs", "150");
        Map<String, String> set = new HashMap<>();
        NativeLibrary.Tunables.apply(p, set::put);
        assertEquals("150", set.get("GGML_VK_SUBMIT_BUDGET_MS"));
    }

    @Test
    void turnsTheVulkanSubmitBudgetOffWhenAsked() {
        Properties p = new Properties();
        p.setProperty("fornax.gpu.submitBudgetMs", "0");
        Map<String, String> set = new HashMap<>();
        NativeLibrary.Tunables.apply(p, set::put);
        assertEquals("0", set.get("GGML_VK_SUBMIT_BUDGET_MS"), "0 reaches ggml, which reads it as no budget");
    }

    @Test
    void leavesGpuGraphsOnWhenAsked() {
        Properties p = new Properties();
        p.setProperty("fornax.gpu.graphs", "true");
        Map<String, String> set = new HashMap<>();
        NativeLibrary.Tunables.apply(p, set::put);
        assertEquals(Map.of("ORT_DISABLE_TELEMETRY", "1", "GGML_VK_SUBMIT_BUDGET_MS", "300"), set);
    }

    @Test
    void turnsGpuGraphsAndOnnxRuntimeTelemetryOffByDefault() {
        Map<String, String> set = new HashMap<>();
        NativeLibrary.Tunables.apply(new Properties(), set::put);
        assertEquals(Map.of("GGML_CUDA_DISABLE_GRAPHS", "1", "ORT_DISABLE_TELEMETRY", "1", "GGML_VK_SUBMIT_BUDGET_MS", "300"), set);
    }

    @Test
    void leavesOnnxRuntimeTelemetryOnWhenAsked() {
        Properties p = new Properties();
        p.setProperty("fornax.onnxruntime.telemetry", "true");
        Map<String, String> set = new HashMap<>();
        NativeLibrary.Tunables.apply(p, set::put);
        assertEquals(Map.of("GGML_CUDA_DISABLE_GRAPHS", "1", "GGML_VK_SUBMIT_BUDGET_MS", "300"), set);
    }

    @Test
    void leavesAnExistingVariableAlone() {
        NativeLibrary.Tunables.setDefault("FORNAX_TEST_KEPT", "first");
        NativeLibrary.Tunables.setDefault("FORNAX_TEST_KEPT", "second");
        assertEquals("first", NativeLibrary.Tunables.nativeEnv("FORNAX_TEST_KEPT"));
    }

    /** C ends a string at a NUL: the engine would be given less than was asked for. */
    @Test
    void aTextWithANulIsNoCString() {
        try (var a = java.lang.foreign.Arena.ofConfined()) {
            for (String t : new String[] {"\0", "a\0", "\0a", "a\0b"})
                org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> NativeLibrary.cString(a, t));
            for (String t : new String[] {"", "a", "\u2400", "é\u0001"})
                org.junit.jupiter.api.Assertions.assertEquals(t, NativeLibrary.string(NativeLibrary.cString(a, t)));
        }
    }

    /** A native string given with its length keeps a NUL byte, which a streamed piece can hold (#687). */
    @Test
    void aStringOfALengthKeepsItsNul() {
        try (var a = java.lang.foreign.Arena.ofConfined()) {
            byte[] bytes = "\0a\0é".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var s = a.allocateFrom(java.lang.foreign.ValueLayout.JAVA_BYTE, bytes);
            assertEquals("\0a\0é", NativeLibrary.string(s, bytes.length));
            assertEquals("\0a", NativeLibrary.string(s, 2));
            assertEquals("", NativeLibrary.string(s, 0));
            org.junit.jupiter.api.Assertions.assertNull(NativeLibrary.string(java.lang.foreign.MemorySegment.NULL, 0));
        }
    }
}
