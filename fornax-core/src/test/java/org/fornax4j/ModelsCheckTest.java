package org.fornax4j;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.commons.annotation.Testable;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModelsCheckTest {
    /** A test as the check finds one (a {@code @Testable} annotation), which JUnit doesn't run here. */
    @Testable @Retention(RetentionPolicy.RUNTIME) @interface Probe {}

    static class Undeclared { @Probe void loads() {} void helper() {} }

    @Models("qwen3-0.6b")
    static class OnTheClass { @Probe void a() {} @Probe @Models("qwen3-coder-30b") void b() {} }

    static class OnTheMethods { @Probe @Models("qwen3-0.6b") void a() {} @Probe @Models({}) void none() {} @Probe void missed() {} }

    static class Inherits extends OnTheClass {}

    abstract static class Base { @Probe void shared() {} }

    static class Outer {
        @Models("qwen3-0.6b") @Nested class Covered extends Base {}
        @Nested class Uncovered extends Base {}
    }

    @Models({"qwen3-0.6b", "smal", "org/repo"})
    static class Typos { @Probe void a() {} @Probe void b() {} }

    @Models(reads = {"qwen3-0.6b", "tokenizer.json", "org/repo/a.gguf@"})
    static class ReadTypos { @Probe void a() {} }

    static List<String> problems(Class<?>... classes) { return ModelsCheck.problems(List.of(classes), ModelNeedsTest.NEEDS); }

    @Test
    void aTestMethodWithoutModelsFails() {
        assertEquals(List.of("ModelsCheckTest$Undeclared#loads: no @Models on it, its class or a class it is in: name the "
                + "models it loads, or @Models({}) if none"), problems(Undeclared.class));
    }

    @Test
    void aMethodIsCoveredByItsOwnItsClassesASuperclassesOrAnEnclosingClasses() {
        assertEquals(List.of(), problems(OnTheClass.class, Inherits.class));
        assertEquals(List.of("ModelsCheckTest$OnTheMethods#missed"), names(problems(OnTheMethods.class)));
        assertEquals(List.of("ModelsCheckTest$Outer$Uncovered#shared"), names(problems(Outer.class)), "an abstract base's test, in each nested class");
    }

    @Test
    void aNameTheCatalogueHasntGotFailsOnce() {
        var problems = problems(Typos.class);
        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.get(0).startsWith("ModelsCheckTest$Typos#a: \"smal\" is no catalogue id"), problems.get(0));
        assertTrue(problems.get(1).startsWith("ModelsCheckTest$Typos#a: \"org/repo\" is no catalogue id"), problems.get(1));
    }

    @Test
    void whatATestReadsIsCheckedToo() {
        var problems = problems(ReadTypos.class);
        assertEquals(2, problems.size(), problems.toString());
        assertTrue(problems.get(0).startsWith("ModelsCheckTest$ReadTypos#a: \"tokenizer.json\" is no catalogue id"), problems.get(0));
        assertTrue(problems.get(1).startsWith("ModelsCheckTest$ReadTypos#a: \"org/repo/a.gguf@\" is no catalogue id"), problems.get(1));
    }

    @Test
    void theIntegrationTestsAreTheTopLevelItClasses(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("org/x"));
        for (String f : List.of("LoadsIT.class", "LoadsIT$Inner.class", "SomeTest.class", "ITHelper.class")) Files.createFile(dir.resolve("org/x/" + f));
        assertEquals(List.of("org.x.LoadsIT"), ModelsCheck.integrationTests(dir));
    }

    static List<String> names(List<String> problems) { return problems.stream().map(p -> p.substring(0, p.indexOf(':'))).toList(); }
}
