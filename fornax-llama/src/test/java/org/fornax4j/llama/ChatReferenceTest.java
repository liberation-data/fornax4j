package org.fornax4j.llama;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which reference file a backend is compared with: its own where it has one ({@link ChatReference#path}), else the shared one. */
class ChatReferenceTest {
    @Test
    void aBackendWithItsOwnReferenceReadsIt() {
        assertEquals("/chat/deepseek-r1-8b.vulkan.txt", ChatReference.path("deepseek-r1-8b", "vulkan"));
    }

    @Test
    void otherBackendsReadTheSharedReference() {
        assertEquals("/chat/deepseek-r1-8b.txt", ChatReference.path("deepseek-r1-8b", "hip"));
        assertEquals("/chat/deepseek-r1-14b.txt", ChatReference.path("deepseek-r1-14b", "vulkan"));
    }

    @Test
    void theBackendNameIsTheOneTheFilesUse() {
        for (String b : new String[] {"Vulkan", "HIP", "Metal"})
            assertEquals(b.toLowerCase(java.util.Locale.ROOT), Devices.backend(b).toLowerCase(java.util.Locale.ROOT));
        assertEquals("hip", Devices.backend("ROCm").toLowerCase(java.util.Locale.ROOT));
        assertEquals("metal", Devices.backend("MTL").toLowerCase(java.util.Locale.ROOT));
    }
}
