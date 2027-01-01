package org.fornax4j.cli;

import org.junit.jupiter.api.Test;
import org.fornax4j.ModelTooLargeException;
import org.fornax4j.NotEnoughMemoryException;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullProgress;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.*;

class FitTest {
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final PrintStream to = new PrintStream(err, true);

    @Test void aNoticeNamesFilesAsPrintable() {
        var bytes = new java.io.ByteArrayOutputStream();
        Fit.notice(new java.io.PrintStream(bytes, true, java.nio.charset.StandardCharsets.UTF_8)).accept("may not fit: evil\u001b]0;x\u0007.gguf");
        String out = bytes.toString(java.nio.charset.StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assertions.assertFalse(out.contains("\u001b") || out.contains("\u0007"), out);
        org.junit.jupiter.api.Assertions.assertTrue(out.startsWith("[fornax] may not fit: evil?]0;x?.gguf"), out);
    }

    @Test void everyCommandThatLoadsAModelTakesForce() {
        for (var flags : List.of(Chat.FLAGS, See.FLAGS, Speak.FLAGS, Transcribe.FLAGS, Image.FLAGS, Song.FLAGS, SmokeTest.FLAGS))
            assertTrue(flags.contains("force"));
        for (String usage : List.of(Chat.USAGE, See.USAGE, Speak.USAGE, Transcribe.USAGE, Image.USAGE, Song.USAGE, SmokeTest.USAGE))
            assertTrue(usage.contains("--force "), usage);
        assertFalse(Server.FLAGS.contains("force"));
    }

    @Test void mainPassesItOn() {
        // what each refuses without a model, rather than the option
        for (String c : List.of("chat", "see", "image", "song", "test", "transcribe")) {
            err.reset();
            assertEquals(2, Main.run(new String[]{c, "--force"}, to, to), c);
            assertFalse(err.toString().contains("unknown option"), c + ": " + err);
        }
    }

    @Test void aRefusalSaysHowToGoOn() {
        var never = assertThrows(Main.Failure.class, () -> Fit.refusals(() -> { throw new ModelTooLargeException("too large"); }));
        assertEquals("too large (--force loads it anyway).", never.getMessage());
        var now = assertThrows(Main.Failure.class, () -> Fit.refusals(() -> { throw new NotEnoughMemoryException("not now"); }));
        assertEquals("not now, or --force to load it anyway.", now.getMessage());
    }

    @Test void withForceNothingIsAsked() {
        Args force = new Args(List.of(), java.util.Map.of(), java.util.Set.of("force"), java.util.Map.of());
        Path none = Path.of("/no/such.gguf");
        Fit.llama(force, none, null, -1, 8192, to);   // would read the file's header, with the engine's library
        Fit.tts(force, none, none, to);
        Fit.files(force, "fornax_no_such", "x", List.of(none), to);
        assertEquals("", err.toString());
    }

    @Test void aMissingEngineIsMainsToExplain() {
        assertEquals(5, Fit.kv(() -> 5));
        assertEquals(0, Fit.kv(() -> { throw new IllegalStateException("not a GGUF"); }));
        var missing = new UnsatisfiedLinkError("no library");   // as kvCacheBytes has it: wrapped, which Main doesn't catch
        assertSame(missing, assertThrows(LinkageError.class, () -> Fit.kv(() -> { throw new RuntimeException(missing); })));
        var bug = new RuntimeException("other");
        assertSame(bug, assertThrows(RuntimeException.class, () -> Fit.kv(() -> { throw bug; })));
    }

    @Test void aModelThatMayNotFitIsNoticed() {
        Args args = new Args(List.of(), java.util.Map.of(), java.util.Set.of(), java.util.Map.of());
        Fit.files(args, "fornax_no_such", "x", List.of(), to);   // no library: what it runs on isn't known
        assertTrue(err.toString().startsWith("[fornax] couldn't check whether x fits in memory"), err.toString());
    }

    /** The library each set is loaded with, seen by which library's setting is read: a relative path is an error. */
    @Test void aSetsLibraryIsTheOneItsEngineLoads() {
        Args args = new Args(List.of(), java.util.Map.of(), java.util.Set.of(), java.util.Map.of());
        var libraries = java.util.Map.of("stable-diffusion.cpp", "stable-diffusion", "acestep.cpp", "fornax_acestep", "yue2.cpp", "fornax_yue2");
        for (var kind : List.of(ModelSet.Kind.IMAGE, ModelSet.Kind.SONG)) for (ModelSet m : ModelCatalog.of(kind)) {
            String setting = "fornax." + libraries.get(m.engine()) + ".lib", before = System.getProperty(setting);
            System.setProperty(setting, "relative");
            try {
                var e = assertThrows(LinkageError.class, () -> Fit.set(args, m, List.of(), to), m.id());
                assertTrue(e.getMessage().contains(setting), e.getMessage());
            } finally {
                if (before == null) System.clearProperty(setting); else System.setProperty(setting, before);
            }
        }
    }

    @Test void aLanguageModelsLibraryIsTheOneThatLoadsIt() {
        Args args = new Args(List.of(), java.util.Map.of(), java.util.Set.of(), java.util.Map.of());
        Path none = Path.of("/no/such.gguf");
        java.util.Map<String, Runnable> loads = java.util.Map.of("fornax_llama", () -> Fit.llama(args, none, null, -1, 8192, to),
                "fornax_tts", () -> Fit.tts(args, none, none, to));
        loads.forEach((library, load) -> {
            String setting = "fornax." + library + ".lib", before = System.getProperty(setting);
            System.setProperty(setting, "relative");
            try {
                var e = assertThrows(LinkageError.class, load::run, library);
                assertTrue(e.getMessage().contains(setting), e.getMessage());
            } finally {
                if (before == null) System.clearProperty(setting); else System.setProperty(setting, before);
            }
        });
    }

    /** The model's own context (--ctx 0) has no size to ask the engine for: this library, which can't be loaded, isn't. */
    @Test void withoutAContextSizeTheKvCacheIsNotAskedFor(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Args args = new Args(List.of(), java.util.Map.of(), java.util.Set.of(), java.util.Map.of());
        Path lib = java.nio.file.Files.writeString(dir.resolve("fake.so"), "no runtime");
        String setting = "fornax.fornax_llama.lib", before = System.getProperty(setting);
        System.setProperty(setting, lib.toString());
        try {
            for (int ctx : new int[]{0, -1}) assertDoesNotThrow(() -> Fit.llama(args, Path.of("/no/such.gguf"), null, -1, ctx, to));
            for (int ctx : new int[]{0, -1})   // nor the window cache's, without a full one or with (#1043)
                for (boolean full : new boolean[]{true, false})
                    assertDoesNotThrow(() -> Fit.llama(args, Path.of("/no/such.gguf"), null, -1, ctx, full, to));
            assertFalse(err.toString().contains("KV cache"), err.toString());
        } finally {
            if (before == null) System.clearProperty(setting); else System.setProperty(setting, before);
        }
    }

    /** fornax server has one line for every pull it makes. */
    @Test void eachSetTooLargeIsNoted() {
        var line = new PullLine(to, false, OptionalLong.of(32_000_000_000L));
        for (String id : List.of("qwen3-4b", "kokoro", "qwen3-4b")) {   // two pulls at once
            var m = ModelCatalog.byName(id).orElseThrow();
            line.progress(new PullProgress(m, m.parts().get(0), 0, 1, PullProgress.Phase.CHECKING, 0, 10, 0, 33_000_000_000L, 0));
        }
        assertEquals(2, err.toString().lines().filter(l -> l.startsWith("  Note: the files are ")).count(), err.toString());
    }

    @Test void aDownloadLargerThanTheMachineIsNotedOnce() {
        var m = ModelCatalog.byName("qwen3-4b").orElseThrow();
        var p = new PullProgress(m, m.parts().get(0), 0, 1, PullProgress.Phase.CHECKING, 0, 10, 0, 33_000_000_000L, 0);
        var line = new PullLine(to, false, OptionalLong.of(32_000_000_000L));
        line.progress(p);
        line.progress(p);
        assertEquals(1, err.toString().lines().filter(l -> l.startsWith("  Note: the files are ")).count(), err.toString());
        for (OptionalLong machine : List.of(OptionalLong.of(33_000_000_000L), OptionalLong.empty())) {
            err.reset();
            new PullLine(to, false, machine).progress(p);
            assertEquals("", err.toString());
        }
    }
}
