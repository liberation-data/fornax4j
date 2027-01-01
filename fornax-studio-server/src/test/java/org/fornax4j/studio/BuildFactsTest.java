package org.fornax4j.studio;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class BuildFactsTest {

    private static BuildFacts facts(String text) throws Exception {
        var p = new Properties();
        p.load(new StringReader(text));
        return BuildFacts.of(p);
    }

    @Test void readsTheCommitAndEachEngineInOrder() throws Exception {
        var f = facts("""
                fornax.commit=500f9a6
                fornax.version=0.4.9
                engines=whisper.cpp,llama.cpp,yue2.cpp,odd.cpp
                llama.cpp.upstream=22b9912
                llama.cpp.patches=19
                whisper.cpp.upstream=v1.9.6
                whisper.cpp.patches=1
                yue2.cpp.upstream=e646d52
                yue2.cpp.patches=0
                """);
        assertEquals("500f9a6", f.commit());
        assertEquals("0.4.9", f.version(), "Fornax4j's version, which the shared server is checked against");
        assertEquals(List.of(new BuildFacts.Engine("whisper.cpp", "v1.9.6", 1), new BuildFacts.Engine("llama.cpp", "22b9912", 19),
                new BuildFacts.Engine("yue2.cpp", "e646d52", 0)), f.engines(), "one without an upstream is left out");
        assertEquals(List.of("v1.9.6 + 1 Fornax4j patch", "22b9912 + 19 Fornax4j patches", "e646d52"),
                f.engines().stream().map(BuildFacts.Engine::version).toList());
    }

    @Test void saysNothingRatherThanGuessWhenTheBuildDidNotWriteIt() throws Exception {
        var f = facts("fornax.commit=\n");
        assertNull(f.commit());
        assertNull(f.version());
        assertEquals(List.of(), f.engines());
    }

    @Test void shipsTheEnginesItLoadsAndAnotherOnlyWhenItsLibraryIsThere() throws Exception {
        var f = facts("""
                engines=llama.cpp,stems.cpp,unshipped.cpp
                llama.cpp.upstream=a
                stems.cpp.upstream=v0.1.8
                unshipped.cpp.upstream=b
                """);
        assertEquals(List.of("llama.cpp"), f.shipped(lib -> false).stream().map(BuildFacts.Engine::name).toList());
        assertEquals(List.of("llama.cpp", "stems.cpp"), f.shipped(Set.of("fornax_demucs")::contains).stream().map(BuildFacts.Engine::name).toList());
    }

    /** The jar's facts are this checkout's: engines.properties' engines, its tags, the patches folders and git's commit. */
    @Test void theBuiltFactsAreThisCheckouts() throws Exception {
        Path root = Path.of("").toAbsolutePath();
        while (!Files.isRegularFile(root.resolve("native/engines.properties"))) root = root.getParent();
        var built = BuildFacts.read();
        var lines = Files.readAllLines(root.resolve("native/engines.properties"));
        var commit = Pattern.compile("^([\\w.+-]+)\\.commit=(\\w+)$");
        var names = lines.stream().map(commit::matcher).filter(Matcher::matches).map(m -> m.group(1)).toList();
        assertEquals(names, built.engines().stream().map(BuildFacts.Engine::name).toList());
        assertTrue(names.containsAll(BuildFacts.LOADED), "every engine the server loads is pinned");
        for (var e : built.engines()) {
            File[] patches = root.resolve("native/patches/" + e.name()).toFile().listFiles((d, n) -> n.endsWith(".patch"));
            assertEquals(patches == null ? 0 : patches.length, e.patches(), e.name());
        }
        var whisper = built.engines().stream().filter(e -> e.name().equals("whisper.cpp")).findFirst().orElseThrow();
        assertTrue(lines.contains("# whisper.cpp " + whisper.upstream()), "the tag from the comment: " + whisper.upstream());
        var llama = built.engines().stream().filter(e -> e.name().equals("llama.cpp")).findFirst().orElseThrow();
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("llama.cpp.commit=" + llama.upstream())) && llama.upstream().length() == 7,
                "no tag, so the short commit: " + llama.upstream());

        var git = new ProcessBuilder("git", "-C", root.toString(), "rev-parse", "--short", "HEAD").start();
        String head = new String(git.getInputStream().readAllBytes()).strip();
        assertEquals(0, git.waitFor());
        assertEquals(head, built.commit());
    }
}
