package org.fornax4j.api;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** {@link Secret}: what it prints, and how it compares (#886). */
class SecretTest {
    private static final String REST = "Abc123xyz789QRS";

    @Test void aKnownPrefixIsShownAndTheRestHidden() {
        assertEquals("hf_…[hidden]", Secret.of("hf_" + REST).toString());
        assertEquals("sk-…[hidden]", Secret.of("sk-" + REST).toString());
        assertEquals("sk-ant-…[hidden]", Secret.of("sk-ant-" + REST).toString(), "the longest prefix wins");
        assertEquals("fxk_…[hidden]", Secret.of("fxk_" + REST).toString());
        assertEquals("Bearer …[hidden]", Secret.of("Bearer hf_" + REST).toString());
    }

    @Test void anUnknownPrefixShowsNothing() {
        assertEquals("[hidden]", Secret.of("ghp_" + REST).toString());
        assertEquals("[hidden]", Secret.of("HF_" + REST).toString(), "prefixes are matched as written");
        assertEquals("[hidden]", Secret.of(REST).toString());
    }

    @Test void aShortValueHidesCompletely() {
        assertEquals("[hidden]", Secret.of("").toString());
        assertEquals("[hidden]", Secret.of("hf_").toString());
        assertEquals("[hidden]", Secret.of("sk-1234567").toString(), "7 after the prefix");
        assertEquals("sk-…[hidden]", Secret.of("sk-12345678").toString(), "8 after the prefix");
        assertEquals("[hidden]", Secret.of("sk-ant-x").toString(), "not sk-'s either: the prefix is sk-ant-");
    }

    @Test void theValueIsRevealedOnlyOnRequest() {
        assertEquals(" hf_" + REST + " ", Secret.of(" hf_" + REST + " ").reveal(), "as given");
        assertThrows(NullPointerException.class, () -> Secret.of(null));
    }

    @Test void equalValuesAreEqualSecrets() {
        Secret a = Secret.of("sk-" + REST), b = Secret.of("sk-" + REST), c = Secret.of("sk-" + REST + "!");
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, c);
        assertNotEquals(a, Secret.of(""));
        assertNotEquals(a, "sk-" + REST, "never equal to its value as text");
        assertNotEquals(a, null);
        Set<Secret> set = new HashSet<>(Set.of(a, c));
        assertTrue(set.contains(b));
        assertNotEquals(("sk-" + REST).hashCode(), a.hashCode(), "not the value's own hash");
    }

    record Holder(String name, Secret key) {}

    @Test void aRecordThatHoldsOnePrintsTheMask() {
        String key = "sk-ant-" + REST;
        String shown = new Holder("laptop", Secret.of(key)).toString();
        assertEquals("Holder[name=laptop, key=sk-ant-…[hidden]]", shown);
        assertEquals("{k=[hidden]}", Map.of("k", Secret.of("short")).toString());
        assertEquals("x [hidden]", "x " + Secret.of("short"));
    }

    @Test void aConfigsTargetsPrintNoKey() {
        String key = "fxk_" + REST;
        var config = FornaxConfig.builder().server(URI.create("https://gpu-box"), key)
                .model("whisper-base.en", URI.create("https://ear-box"), " sk-" + REST + " ").build();
        FornaxConfig.Target target = config.target("whisper-base.en");
        assertEquals(Secret.of("sk-" + REST), target.key(), "stripped, as before");
        assertEquals("sk-…[hidden]", target.key().toString());
        for (Object o : new Object[] {config, config.fallback(), target, config.fallback().key()}) {
            assertFalse(o.toString().contains(REST), o.toString());
        }
        assertEquals("fxk_…[hidden]", config.fallback().key().toString());
    }
}
