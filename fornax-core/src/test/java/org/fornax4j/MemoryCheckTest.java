package org.fornax4j;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryCheckTest {
    private static final long GB = 1_000_000_000L;
    private final List<String> said = new ArrayList<>();

    private void check(long atLeast, long likely, Memory.Room room) { check(atLeast, likely, 0, room); }

    private void check(long atLeast, long likely, long kv, Memory.Room room) {
        MemoryCheck.check("m.gguf", new Memory.Need(atLeast * GB, likely * GB), new MemoryCheck.Parts("the parts", kv * GB), Optional.ofNullable(room), said::add);
    }

    @Test void whatTheMachineCantHoldIsRefusedWithBothNumbers() {
        var e = assertThrows(ModelTooLargeException.class, () -> check(33, 40, new Memory.Room(20 * GB, 32 * GB)));
        assertTrue(e.getMessage().startsWith("m.gguf needs at least 33.0 GB of memory, and this machine has 32.0 GB"), e.getMessage());
    }

    @Test void whatDoesNotFitNowIsRefusedWithWhatIsFree() {
        var e = assertThrows(NotEnoughMemoryException.class, () -> check(21, 25, new Memory.Room(20 * GB, 32 * GB)));
        assertEquals(NotEnoughMemoryException.class, e.getClass());
        assertTrue(e.getMessage().startsWith("m.gguf needs at least 21.0 GB of memory, and 20.0 GB is free now"), e.getMessage());
    }

    /** A Mac's free memory reads low while a model's file is mapped: what isn't free now goes on, with a notice. */
    @Test void whereFreeMayReadLowWhatIsNotFreeNowIsANotice() {
        check(21, 25, new Memory.Room(20 * GB, 32 * GB).trusted(Memory.Trust.MAY_READ_LOW));
        assertEquals(List.of("m.gguf needs at least 21.0 GB of memory, and 20.0 GB reads as free now, but that may read low while"
                + " a model's file is mapped, so it is loaded anyway. If it fails, close something that uses a lot, or try a smaller model or quant"), said);
    }

    @Test void whereFreeMayReadLowWhatTheMachineCantHoldIsStillRefused() {
        assertThrows(ModelTooLargeException.class, () -> check(33, 40, new Memory.Room(20 * GB, 32 * GB).trusted(Memory.Trust.MAY_READ_LOW)));
        assertEquals(List.of(), said);
    }

    /** Trust only softens a refusal: what may not fit has the same notice either way, and what fits has none. */
    @Test void whereFreeMayReadLowWhatMayNotFitAndWhatFitsAreAsBefore() {
        var low = new Memory.Room(20 * GB, 32 * GB, 10 * GB).trusted(Memory.Trust.MAY_READ_LOW);
        check(5, 100, low);
        check(5, 100, low.trusted(Memory.Trust.FIRM));
        assertEquals(2, said.size());
        assertEquals(said.get(1), said.get(0));
        assertTrue(said.get(0).startsWith("m.gguf may not fit"), said.get(0));
        said.clear();
        check(1, 1, new Memory.Room(20 * GB, 32 * GB).trusted(Memory.Trust.MAY_READ_LOW));
        assertEquals(List.of(), said);
    }

    /** It is the reader's word that decides, not the OS:a Mac's reader through the whole check, then the same room read as firm. */
    @Test void theReadersTrustDecidesAndNotTheMachine() {
        var mac = new MemoryReader(new MacMemory(java.util.Map.of("hw.memsize", 32 * GB, "kern.memorystatus_level", 50L)::get), GpuReader.UNIFIED);
        var room = mac.room(true);
        assertEquals(Memory.Trust.MAY_READ_LOW, room.orElseThrow().trust());
        MemoryCheck.check("m.gguf", new Memory.Need(20 * GB, 20 * GB), new MemoryCheck.Parts("the parts", 0), room, said::add);
        assertEquals(1, said.size());
        var firm = MadeUp.unified(room.orElseThrow().trusted(Memory.Trust.FIRM)).room(true);
        assertThrows(NotEnoughMemoryException.class,
                () -> MemoryCheck.check("m.gguf", new Memory.Need(20 * GB, 20 * GB), new MemoryCheck.Parts("the parts", 0), firm, said::add));
    }

    @Test void aGuessOnlySaysSo() {
        check(0, 100, new Memory.Room(20 * GB, 32 * GB, 10 * GB));
        assertEquals(List.of("m.gguf may not fit: it needs about 100.0 GB of memory (the parts), and 10.0 GB is free"), said);
    }

    @Test void whatIsFarOverProbablyWontFit() {
        check(12, 24, 12, new Memory.Room(20 * GB, 32 * GB, 10 * GB));   // 24 less a quarter of 12 is 21
        assertEquals(List.of("m.gguf probably won't fit: it needs about 24.0 GB of memory (the parts), and 20.0 GB is free."
                + " A smaller model, quant or context needs less"), said);
    }

    @Test void probableTakesWhatIsCertainAndMoreThanAQuarterToSpare() {
        var room = new Memory.Room(20 * GB, 32 * GB, 1);
        var need = new Memory.Need(8 * GB, 100 * GB);   // the weights that are only mapped don't count
        assertFalse(MemoryCheck.probable(need, 0, room));
        assertFalse(MemoryCheck.probable(need, 16 * GB, room));       // 20: just what is free
        assertTrue(MemoryCheck.probable(need, 16 * GB + 4, room));
        assertTrue(MemoryCheck.probable(need, 1L << 60, room));
        assertFalse(MemoryCheck.probable(new Memory.Need(0, 1000 * GB), 1000 * GB, room));   // nothing certain: layers on the CPU
    }

    @Test void aLimitThatMayNotCountIsNamedAndNeverProbable() {
        check(5, 12, new Memory.Room(20 * GB, 32 * GB, 8 * GB, true));
        assertEquals(List.of("m.gguf may not fit: it needs about 12.0 GB of memory (the parts), and 8.0 GB is free, going by this"
                + " process's memory limit, which may not count what a GPU uses"), said);
    }

    @Test void aLimitIsNotBlamedForWhatDoesNotFitWithoutIt() {
        check(5, 22, new Memory.Room(20 * GB, 32 * GB, 8 * GB, true));
        assertEquals(List.of("m.gguf may not fit: it needs about 22.0 GB of memory (the parts), and 20.0 GB is free"), said);
        check(5, 20, new Memory.Room(20 * GB, 32 * GB, 8 * GB, true));   // all that is free: only the limit is in its way
        assertTrue(said.get(1).contains("8.0 GB is free, going by this process's memory limit"), said.get(1));
    }

    @Test void whatFitsUnderALimitOnlyIntoTheReserveSaysBoth() {
        check(5, 12, new Memory.Room(20 * GB, 32 * GB, 13 * GB, true));
        assertEquals(List.of("m.gguf may not fit: it needs about 12.0 GB of memory (the parts), and 13.0 GB is free, of which 4.0 GB is best left"
                + " for the rest of the machine, going by this process's memory limit, which may not count what a GPU uses"), said);
    }

    @Test void noMoreIsBestLeftThanIsFree() {
        check(0, 1, new Memory.Room(GB, 32 * GB));
        check(0, 0, new Memory.Room(0, 32 * GB));
        assertTrue(said.get(0).endsWith("and 1.0 GB is free, of which 1.0 GB is best left for the rest of the machine"), said.get(0));
        assertTrue(said.get(1).endsWith("and 0.0 GB is free, of which 0.0 GB is best left for the rest of the machine"), said.get(1));
    }

    @Test void whatFitsOnlyIntoTheReserveSaysSo() {
        check(5, 18, new Memory.Room(20 * GB, 32 * GB));
        assertEquals(List.of("m.gguf may not fit: it needs about 18.0 GB of memory (the parts), and 20.0 GB is free, of which 4.0 GB"
                + " is best left for the rest of the machine"), said);
    }

    private void onGpu(long atLeast, long likely, long onGpu, Memory.Room room) {
        MemoryCheck.check("m.gguf", new Memory.Need(atLeast * GB, likely * GB, onGpu * GB), new MemoryCheck.Parts("the parts", 0), Optional.of(room), said::add);
    }

    private static Memory.Room card(boolean kindRead) {
        return new Memory.Room(68 * GB, 72 * GB, 68 * GB, false, new Memory.Vram(8 * GB, 8 * GB, 8 * GB, kindRead));
    }

    @Test void whatIsOverTheCardSaysHowMuchAndWhatMayHappen() {
        onGpu(30, 32, 31, card(true));
        assertEquals(List.of("m.gguf may not fit on the graphics card: it wants about 31.0 GB there, of 32.0 GB in all (the parts), and 8.0 GB is free."
                + " What doesn't fit may run from the system's memory, and slower, or not load"), said);
    }

    @Test void aCardThatMayNotBeOneIsSaidToBeTakenForOne() {
        onGpu(30, 32, 32, card(false));
        assertTrue(said.get(0).endsWith("or not load. Whether the GPU has memory of its own couldn't be read: it is taken to"), said.get(0));
        onGpu(6, 8, 8, card(false));
        assertEquals(1, said.size());   // it fits either way
    }

    @Test void everyNoticeSaysThatACardMayNotBeOne() {
        onGpu(0, 62, 62, card(false));   // into the reserve
        onGpu(0, 69, 69, card(false));   // over all that is free
        MemoryCheck.check("m.gguf", new Memory.Need(60 * GB, 80 * GB), new MemoryCheck.Parts("the parts", 20 * GB), Optional.of(card(false)), said::add);
        assertTrue(said.get(2).startsWith("m.gguf probably won't fit"), said.get(2));
        for (String s : said) assertTrue(s.endsWith(". Whether the GPU has memory of its own couldn't be read: it is taken to"), s);
        assertEquals(3, said.size());
    }

    @Test void aGpuBesideTheCardThatHasTheSystemsMemoryIsNoRoomOnIt() {
        onGpu(0, 8, 8, new Memory.Room(70 * GB, 76 * GB, 70 * GB, false, new Memory.Vram(10 * GB, 12 * GB, 6 * GB, true)));
        assertTrue(said.get(0).contains("it wants about 8.0 GB there, of 8.0 GB in all (the parts), and 6.0 GB is free."), said.get(0));
    }

    @Test void otherModelsAreWantedOnTheGpuWhole() {
        assertEquals(new Memory.Need(0, 9, 9), MemoryCheck.need(9));
    }

    /** With the last 2 GB of the system's: all of them are best left, and the card's aren't. */
    @Test void whatIsBestLeftIsTheSystemsOwn() {
        onGpu(0, 9, 7, new Memory.Room(10 * GB, 72 * GB, 10 * GB, false, new Memory.Vram(8 * GB, 8 * GB, 8 * GB, true)));
        assertEquals(List.of("m.gguf may not fit: it needs about 9.0 GB of memory (the parts), and 10.0 GB is free, of which 2.0 GB is best left"
                + " for the rest of the machine"), said);
    }

    @Test void exactlyWhatIsHadBesideTheReserveIsOnlyOverTheCard() {
        onGpu(0, 60, 60, card(true));
        assertTrue(said.get(0).startsWith("m.gguf may not fit on the graphics card"), said.get(0));
        onGpu(0, 68, 68, card(true));   // all that is free: the reserve is why
        assertTrue(said.get(1).endsWith("68.0 GB is free, of which 8.0 GB is best left for the rest of the machine"), said.get(1));
    }

    @Test void overAllThereIsItIsNotTheCardThatIsBlamed() {
        onGpu(30, 62, 62, card(true));   // 8 of the system's 64 are kept: 60
        assertEquals(List.of("m.gguf may not fit: it needs about 62.0 GB of memory (the parts), and 68.0 GB is free, of which 8.0 GB is best left"
                + " for the rest of the machine"), said);
    }

    @Test void whatCannotFitInAllIsRefusedBesideACardToo() {
        assertThrows(NotEnoughMemoryException.class, () -> onGpu(69, 69, 69, card(true)));
        assertThrows(ModelTooLargeException.class, () -> onGpu(73, 73, 73, card(false)));
        assertEquals(List.of(), said);
    }

    @Test void theFigureSaysWhatItIsMadeOf() {
        assertEquals(new MemoryCheck.Parts("weights 4.0 GB; working memory isn't counted", 0), MemoryCheck.parts(4 * GB, 0, 0));
        assertEquals(new MemoryCheck.Parts("weights 4.0 GB, with it 1.0 GB, KV cache 2.0 GB, estimated; working memory isn't counted", 2 * GB),
                MemoryCheck.parts(4 * GB, GB, 2 * GB));
        // a sliding-window model's window cache at the context's size: what it adds for prompt reuse (#1043)
        assertEquals(new MemoryCheck.Parts("weights 12.0 GB, KV cache 1.7 GB, estimated (window cache at full context, +1.6 GB, "
                        + "for prompt reuse); working memory isn't counted", 1_700_000_000L),
                MemoryCheck.parts(12 * GB, 0, 1_700_000_000L, 1_600_000_000L));
        assertEquals(MemoryCheck.parts(12 * GB, 0, 2 * GB), MemoryCheck.parts(12 * GB, 0, 2 * GB, 0), "none: nothing said");
    }

    @Test void whatFitsSaysNothing() {
        check(1, 2, new Memory.Room(20 * GB, 32 * GB));
        assertEquals(List.of(), said);
    }

    @Test void memoryThatCantBeReadRefusesNothing() {
        check(1000, 1000, null);
        assertEquals(1, said.size());
        assertTrue(said.get(0).startsWith("couldn't check whether m.gguf fits"), said.get(0));
    }

    @Test void onlyWhatIsAllOnTheGpuCanBeRefused() {
        assertEquals(5, MemoryCheck.atLeast(-1, Optional.of(true), 5, 9));
        assertEquals(9, MemoryCheck.atLeast(-1, Optional.of(true), 10, 9));   // never more than the likely figure
        assertEquals(0, MemoryCheck.atLeast(0, Optional.of(true), 5, 9));
        assertEquals(0, MemoryCheck.atLeast(99, Optional.of(true), 5, 9));
        assertEquals(0, MemoryCheck.atLeast(-1, Optional.of(false), 5, 9));
        assertEquals(0, MemoryCheck.atLeast(-1, Optional.empty(), 5, 9));
    }

    @Test void whenItIsOffNothingIsSaidAndNothingRead() {
        java.nio.file.Path none = java.nio.file.Path.of("none.gguf");
        MemoryCheck.languageModel("fornax_no_such", none, List.of(), -1, () -> 0, said::add);
        MemoryCheck.files("fornax_no_such", "x", List.of(none), said::add);
        assertEquals(2, said.size());
        System.setProperty(MemoryCheck.PROPERTY, "off");
        try {
            MemoryCheck.languageModel("fornax_no_such", none, List.of(), -1, () -> { throw new AssertionError("read"); }, said::add);
            MemoryCheck.files("fornax_no_such", "x", List.of(none), said::add);
            assertEquals(MemoryCheck.Fit.UNKNOWN, MemoryCheck.fit("fornax_no_such", 1));   // a variant's fit, not read either
            assertTrue(MemoryCheck.most().isEmpty());
        } finally {
            System.clearProperty(MemoryCheck.PROPERTY);
        }
        assertEquals(2, said.size());
    }

    /** With a library that is a CPU build's, and then one that names a GPU runtime but may run on the CPU. */
    @Test void whatTheLibraryRunsOnDecides(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var machine = MadeUp.unified(new Memory.Room(60 * GB, 64 * GB));
        var lib = dir.resolve("fake.so");
        var gguf = java.nio.file.Files.writeString(dir.resolve("m.gguf"), "not one");
        String setting = "fornax.fornax_fake.lib", allow = System.getProperty(GpuCheck.ALLOW_CPU);
        System.setProperty(setting, lib.toString());
        try {
            java.nio.file.Files.writeString(lib, "no runtime");
            MemoryCheck.languageModel("fornax_fake", gguf, List.of(), -1, () -> 1L << 60, said::add, machine);
            assertEquals(1, said.size());
            assertTrue(said.get(0).startsWith("m.gguf may not fit: it needs about 1152921504.6 GB"), said.get(0));
            said.clear();
            MemoryCheck.languageModel("fornax_fake", gguf, List.of(), -1, () -> 1L << 60, () -> 1L << 59, said::add, machine);
            assertTrue(said.get(0).contains("estimated (window cache at full context, +576460752.3 GB, for prompt reuse)"),
                    "the memory line says what the full window cache adds: " + said.get(0));
            MemoryCheck.files("fornax_fake", "x", List.of(gguf), said::add, machine);
            assertTrue(said.stream().noneMatch(s -> s.startsWith("couldn't")), said.toString());
            said.clear();
            var large = dir.resolve("large.gguf");
            try (var f = new java.io.RandomAccessFile(large.toFile(), "rw")) { f.setLength(1L << 43); }   // sparse: more than a machine has
            MemoryCheck.files("fornax_fake", "x", List.of(large), said::add, machine);
            assertTrue(said.get(0).startsWith("x may not fit: it needs about 8796.1 GB of memory (its files: some may be freed"), said.toString());
            // a video clip's working memory is counted with its files (#947): over what is free, said as both
            said.clear();
            MemoryCheck.files("fornax_fake", "x", List.of(gguf), 62 * GB, said::add, machine);
            assertTrue(said.get(0).startsWith("x may not fit: it needs about 62.0 GB of memory (its files 0.0 GB, working memory 62.0 GB, measured), and 60.0 GB is free"),
                    said.toString());
            said.clear();
            MemoryCheck.files("fornax_fake", "x", List.of(gguf), 1, said::add, machine);
            assertTrue(said.isEmpty(), said.toString());
            java.nio.file.Files.writeString(lib, "libvulkan.so.1");
            System.setProperty(GpuCheck.ALLOW_CPU, "true");
            said.clear();
            MemoryCheck.languageModel("fornax_fake", gguf, List.of(), -1, () -> 1L << 60, said::add, machine);
            assertEquals(1, said.size());
            assertTrue(said.get(0).startsWith("couldn't check whether m.gguf fits"), said.get(0));
        } finally {
            System.clearProperty(setting);
            if (allow == null) System.clearProperty(GpuCheck.ALLOW_CPU); else System.setProperty(GpuCheck.ALLOW_CPU, allow);
        }
    }

    @Test void whatIsLoadedWithItCounts(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var lib = java.nio.file.Files.writeString(dir.resolve("fake.so"), "no runtime");
        var gguf = java.nio.file.Files.write(dir.resolve("m.gguf"), new byte[100_000_000]);
        var mmproj = java.nio.file.Files.write(dir.resolve("mmproj.gguf"), new byte[200_000_000]);
        System.setProperty("fornax.fornax_fake.lib", lib.toString());
        try {
            var machine = MadeUp.unified(new Memory.Room(60 * GB, 64 * GB));
            MemoryCheck.languageModel("fornax_fake", gguf, List.of(mmproj), -1, () -> 1_000_000 * GB, said::add, machine);
            assertTrue(said.get(0).startsWith("m.gguf may not fit: it needs about 1000000.3 GB of memory (weights 0.1 GB, with it 0.2 GB,"
                    + " KV cache 1000000.0 GB, estimated;"), said.get(0));
        } finally {
            System.clearProperty("fornax.fornax_fake.lib");
        }
    }

    @Test void aGpuThatMayBeHiddenIsNotCertain() {
        for (String s : List.of("GGML_VK_VISIBLE_DEVICES", "GGML_DISABLE_VULKAN", "GGML_METAL_DEVICES", "GGML_METAL_BF16_DISABLE", "GGML_VK_FORCE_MAX_BUFFER_SIZE",
                "GGML_VK_FORCE_MAX_ALLOCATION_SIZE"))
            assertTrue(MemoryCheck.mayHideGpu(java.util.Map.of(s, "")), s);
        assertFalse(MemoryCheck.mayHideGpu(java.util.Map.of("PATH", "/bin")));
    }

    @Test void anAbsurdContextIsOnlyANotice(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = java.nio.file.Files.writeString(dir.resolve("m.gguf"), "with a size, for the sum to overflow");
        for (long kv : new long[]{Long.MAX_VALUE, Long.MIN_VALUE})
            MemoryCheck.languageModel("fornax_no_such", file, List.of(), -1, () -> kv, said::add);
        assertEquals(2, said.size());
    }

    @Test void onlyOffTurnsItOff() {
        for (String s : List.of("off", "OFF", " off ")) assertTrue(MemoryCheck.off(s), s);
        for (String s : List.of("", "on", "false")) assertFalse(MemoryCheck.off(s), s);
        assertFalse(MemoryCheck.off(null));
    }

    @Test void aWorkersRefusalIsTheSameHere() throws Exception {
        for (Class<?> c : List.of(NotEnoughMemoryException.class, ModelTooLargeException.class))
            assertEquals("why", ((Exception) c.getConstructor(String.class).newInstance("why")).getMessage());
    }

    /** A model's fit, for choosing among its variants (#931): fits, little room, not now, too large, or not known. */
    @Test
    void aSizesFitIsSaidAsTheCheckWouldAnswerIt() {
        var room = new Memory.Room(20 * GB, 32 * GB);
        assertEquals(MemoryCheck.Fit.FITS, MemoryCheck.fit(new Memory.Need(GB, GB, GB), Optional.of(room)));
        assertEquals(MemoryCheck.Fit.LITTLE_ROOM, MemoryCheck.fit(new Memory.Need(19 * GB, 19 * GB, 19 * GB), Optional.of(room)));
        assertEquals(MemoryCheck.Fit.NOT_NOW, MemoryCheck.fit(new Memory.Need(25 * GB, 25 * GB, 25 * GB), Optional.of(room)));
        assertEquals(MemoryCheck.Fit.TOO_LARGE, MemoryCheck.fit(new Memory.Need(40 * GB, 40 * GB, 40 * GB), Optional.of(room)));
        assertEquals(MemoryCheck.Fit.UNKNOWN, MemoryCheck.fit(new Memory.Need(GB, GB, GB), Optional.empty()));
    }
}
