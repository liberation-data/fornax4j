package org.fornax4j.testmemory;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * A test class for {@link ReferencesTest} and {@link GpuMemoryConditionTest} to read, never run: its models are named in
 * each of the ways integration tests name theirs.
 */
@Disabled("read by ReferencesTest and GpuMemoryConditionTest, not run")
class Fixture {
    enum Weights {
        SMALL("org/small", "small.gguf"), BIG("org/big", "big.gguf");

        final String repo, file;

        Weights(String repo, String file) { this.repo = repo; this.file = file; }
    }

    /** As HfCache.find. */
    static String find(String repo, String file) { return repo + file; }

    @BeforeAll
    static void setUp() { find("org/setup", "setup.gguf"); }

    @Test void byEnum() { Weights.SMALL.toString(); }

    @Test void byLiterals() { find("org/lit", "lit.safetensors"); }

    @Test void byName() { "big".length(); }

    @Test void inALambda() {
        Supplier<String> s = () -> find("org/lambda", "lambda.gguf");
        s.get();
    }

    @Test void throughAHelper() { helper(); }

    private void helper() { find("org/helper", "helper.gguf"); }

    @Test void throughAnotherClass() { Elsewhere.load(); }

    @Test void inAConcatenation() { concat("org/x"); }

    static String concat(String repo) { return repo + "|concat-part"; }

    @ParameterizedTest
    @MethodSource("weights")
    void parameterized(Weights w) { w.toString(); }

    static Stream<Weights> weights() { return Stream.of(Weights.BIG); }

    /** Each subclass names its own model, as DeepSeekIT's nested classes do. */
    abstract static class Base {
        abstract Weights weights();

        @Test void loads() { weights().toString(); }
    }

    @Nested class Small extends Base {
        @Override Weights weights() { return Weights.SMALL; }
    }

    @Nested class Big extends Base {
        @Override Weights weights() { return Weights.BIG; }
    }
}

/** A class the test calls into, whose models aren't followed. */
class Elsewhere {
    static void load() { Fixture.find("org/elsewhere", "elsewhere.gguf"); }
}
