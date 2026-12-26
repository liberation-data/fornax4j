package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModelsCheckTest {
    @TempDir Path root;

    /** The annotation's name, split so that checkModels doesn't read these fixtures as this file's own. */
    static final String MODELS = "@" + "Models";

    void test(String module, String name, String body) throws Exception {
        Path f = root.resolve(module + "/src/test/java/org/x/" + name + ".java");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "package org.x;\n" + body + "\nclass " + name + " {}\n");
    }

    @Test
    void anIntegrationTestWithoutModelsFails() throws Exception {
        test("m", "LoadsIT", "");
        test("m", "SomeTest", "");   // a unit test needn't declare any
        assertEquals(List.of("m/src/test/java/org/x/LoadsIT.java: an integration test with no @Models: name the models it loads, "
                + "or @Models({}) if none"), ModelsCheck.problems(root, ModelNeedsTest.NEEDS));
    }

    @Test
    void declaredOnesPassWhateverTheirForm() throws Exception {
        test("m", "OneIT", MODELS + "(\"tiny\")");
        test("m", "SeveralIT", MODELS + "({\"qwen3-0.6b\",\n        \"org/repo/dir/file.gguf\"})");
        test("m", "NoneIT", MODELS + "({})");
        test("n", "MethodsIT", "/** on its methods */ class X { " + MODELS + "(\"qwen3-coder-30b\") void a() {} }");
        assertEquals(List.of(), ModelsCheck.problems(root, ModelNeedsTest.NEEDS));
    }

    @Test
    void aNameTheCatalogueHasntGotOrAConstantFails() throws Exception {
        test("m", "TypoIT", MODELS + "({\"qwen3-0.6b\", \"smal\"})");
        test("m", "ConstantIT", MODELS + "(NAME)");
        test("m", "HelperTest", MODELS + "(\"org/repo\")");
        var problems = ModelsCheck.problems(root, ModelNeedsTest.NEEDS);
        assertEquals(3, problems.size(), problems.toString());
        assertTrue(problems.get(0).startsWith("m/src/test/java/org/x/ConstantIT.java: " + MODELS + "(NAME) isn't string literals"), problems.get(0));
        assertTrue(problems.get(1).startsWith("m/src/test/java/org/x/HelperTest.java: \"org/repo\" is no catalogue id"), problems.get(1));
        assertTrue(problems.get(2).startsWith("m/src/test/java/org/x/TypoIT.java: \"smal\" is no catalogue id"), problems.get(2));
    }
}
