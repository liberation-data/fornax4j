package org.fornax4j.testmemory;

import org.fornax4j.testmemory.Catalogue.File;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ReferencesTest {
    final References refs = new References(Fixture.class.getClassLoader());

    static Method method(Class<?> c, String name) {
        for (Class<?> k = c; k != null; k = k.getSuperclass())
            for (Method m : k.getDeclaredMethods()) if (m.getName().equals(name)) return m;
        throw new AssertionError(name);
    }

    References.Found of(String method) { return refs.ofMethod(Fixture.class, method(Fixture.class, method)); }

    @Test
    void aModelFileIsPairedWithTheRepoNamedBeforeIt() {
        assertEquals(List.of(new File("org/a", "a.gguf"), new File("org/b", "dir/b.safetensors"), new File("org/b", "c.bin")),
                References.files(List.of("x.gguf", "org/a", "a.gguf", "words", "org/b", "dir/b.safetensors", "c.bin")));
        assertTrue(References.isRepo("Qwen/Qwen3-0.6B-GGUF"));
        assertFalse(References.isRepo("onnx/model.onnx"), "a file in a folder isn't a repo");
        assertFalse(References.isRepo("split_files/vae/flux2-vae.safetensors"));
        assertFalse(References.isModelFile("not a model.gguf"), "a sentence isn't a file");
    }

    @Test
    void theClassSetupIsPartOfEveryTest() {
        assertEquals(List.of(new File("org/setup", "setup.gguf")), List.copyOf(refs.ofClass(Fixture.class).files()));
        assertTrue(of("byName").files().contains(new File("org/setup", "setup.gguf")));
    }

    @Test
    void anEnumConstantGivesTheFilesItsFieldsName() {
        assertTrue(of("byEnum").files().contains(new File("org/small", "small.gguf")), of("byEnum").toString());
        assertFalse(of("byEnum").files().contains(new File("org/big", "big.gguf")), "only the constant read");
    }

    @Test
    void literalsLambdasAndOwnHelpersAreRead() {
        assertTrue(of("byLiterals").files().contains(new File("org/lit", "lit.safetensors")));
        assertTrue(of("inALambda").files().contains(new File("org/lambda", "lambda.gguf")));
        assertTrue(of("throughAHelper").files().contains(new File("org/helper", "helper.gguf")));
        assertTrue(of("byName").strings().contains("big"));
        assertTrue(of("inAConcatenation").strings().contains("|concat-part"), "a concatenation's constant part");
    }

    @Test
    void anotherClassIsntFollowed() {
        assertEquals(List.of(new File("org/setup", "setup.gguf")), List.copyOf(of("throughAnotherClass").files()));
    }

    @Test
    void aMethodSourceIsPartOfItsTest() {
        assertTrue(of("parameterized").files().contains(new File("org/big", "big.gguf")), of("parameterized").toString());
    }

    @Test
    void aCallDispatchesAsOnTheTestsInstance() {
        var small = refs.ofMethod(Fixture.Small.class, method(Fixture.Small.class, "loads")).files();
        var big = refs.ofMethod(Fixture.Big.class, method(Fixture.Big.class, "loads")).files();
        assertTrue(small.contains(new File("org/small", "small.gguf")) && !small.contains(new File("org/big", "big.gguf")), small.toString());
        assertTrue(big.contains(new File("org/big", "big.gguf")) && !big.contains(new File("org/small", "small.gguf")), big.toString());
        assertTrue(small.contains(new File("org/setup", "setup.gguf")), "the enclosing class's setup: " + small);
    }
}
