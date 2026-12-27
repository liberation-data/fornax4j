package org.fornax4j.llama;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.Call;
import org.fornax4j.Wire;
import org.fornax4j.Worker;
import org.fornax4j.WorkerService;

import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The header reader's helper process, hosting a stub in place of {@link HeaderService}: no engine library needed. Each
 * read runs in another process; one that crashes it or takes too long leaves the file unreadable, and kept; the next
 * read gets a new helper; an idle helper ends.
 */
class HeaderReaderTest {
    static final Worker.Options FAST = Worker.Options.DEFAULT.withBackoff(Duration.ofMillis(20), Duration.ofMillis(200));

    HeaderReader reader;

    HeaderReader reader(Duration idle, Duration timeout) {
        return reader = new HeaderReader(Stub.class.getName(), idle, timeout, FAST);
    }

    @AfterEach void close() { if (reader != null) reader.close(); }

    @Test
    void aHeaderIsReadInAnotherProcess() {
        var r = reader(Duration.ofMinutes(1), Duration.ofSeconds(30));
        ChatTemplates.Read read = r.chatTraits(Path.of("qwen3.gguf"));
        assertEquals(new ChatTemplates.Read(ChatTemplates.TOOLS_NATIVE | ChatTemplates.THINKING, null, true), read);
        assertTrue(r.running());
        assertNotEquals(ProcessHandle.current().pid(), r.pid());
        assertEquals(Long.toString(r.pid()), r.chatTraits(Path.of("pid")).error(), "read by the helper");
        assertEquals(4096L, r.kvBytes("qwen3.gguf", 4096, 1, true));
        assertEquals(512L, r.kvBytes("qwen3.gguf", 4096, 4, false), "the slots and the window cache reach the helper");
    }

    @Test
    void anUnreadableFileSaysWhy() {
        var r = reader(Duration.ofMinutes(1), Duration.ofSeconds(30));
        assertEquals(new ChatTemplates.Read(ChatTemplates.UNREADABLE, "no template", true), r.chatTraits(Path.of("bad")));
        var x = assertThrows(GgufHeaders.Unreadable.class, () -> r.kvBytes("bad", 4096, 1, true), "said of the file: kept");
        assertEquals("not a GGUF", x.getMessage());
    }

    /** A reader that can't read (closed here; a helper that won't start alike) says nothing of the file: not kept. */
    @Test
    void aReaderThatCantReadSaysNothingOfTheFile() {
        var r = reader(Duration.ofMinutes(1), Duration.ofSeconds(30));
        r.close();
        var x = assertThrows(IllegalStateException.class, () -> r.kvBytes("qwen3.gguf", 4096, 1, true));
        assertFalse(x instanceof GgufHeaders.Unreadable, x.toString());
    }

    @Test
    void aReadThatCrashesTheHelperLeavesTheFileUnreadableAndTheNextReadGetsANewOne() {
        var r = reader(Duration.ofMinutes(1), Duration.ofSeconds(30));
        r.chatTraits(Path.of("qwen3.gguf"));
        long first = r.pid();
        ChatTemplates.Read crashed = r.chatTraits(Path.of("crash"));
        assertEquals(ChatTemplates.UNREADABLE, crashed.bits());
        assertTrue(crashed.kept(), "the same bytes would crash it again");
        assertTrue(crashed.error().startsWith("the helper process reading its header crashed"), crashed.error());
        assertEquals(ChatTemplates.TOOLS_NATIVE | ChatTemplates.THINKING, r.chatTraits(Path.of("qwen3.gguf")).bits());
        assertNotEquals(first, r.pid());
        var x = assertThrows(GgufHeaders.Unreadable.class, () -> r.kvBytes("crash", 4096, 1, true), "the same bytes would crash it again");
        assertTrue(x.getMessage().startsWith("crash: the helper process reading its header crashed"), x.getMessage());
    }

    @Test
    void aReadThatTakesTooLongEndsTheHelper() {
        var r = reader(Duration.ofMinutes(1), Duration.ofSeconds(2));
        r.chatTraits(Path.of("qwen3.gguf"));
        long first = r.pid();
        long t0 = System.nanoTime();
        ChatTemplates.Read late = r.chatTraits(Path.of("hang"));
        double seconds = (System.nanoTime() - t0) / 1e9;
        assertEquals(ChatTemplates.UNREADABLE, late.bits());
        assertTrue(late.kept());
        assertEquals("reading its header took longer than 2 s, and the helper process reading it was ended", late.error());
        assertTrue(seconds < 10, "ended at its time limit, not at the hang's end: " + seconds + " s");
        assertTrue(ProcessHandle.of(first).map(p -> !p.isAlive()).orElse(true) || waitForEnd(first), "the helper was ended");
        assertEquals(ChatTemplates.TOOLS_NATIVE | ChatTemplates.THINKING, r.chatTraits(Path.of("qwen3.gguf")).bits());
        assertNotEquals(first, r.pid());
    }

    /**
     * The worker waits out a backoff before it restarts after a crash; that wait isn't the next file's to pay, against
     * its time limit: a good file read after a crash is read, not ended as too long and kept unreadable.
     */
    @Test
    void aCrashsRestartWaitIsNotCountedAgainstTheNextRead() {
        reader = new HeaderReader(Stub.class.getName(), Duration.ofMinutes(1), Duration.ofSeconds(2),
                Worker.Options.DEFAULT.withBackoff(Duration.ofSeconds(5), Duration.ofSeconds(5)));
        assertEquals(ChatTemplates.UNREADABLE, reader.chatTraits(Path.of("crash")).bits());
        assertEquals(new ChatTemplates.Read(ChatTemplates.TOOLS_NATIVE | ChatTemplates.THINKING, null, true),
                reader.chatTraits(Path.of("qwen3.gguf")));
    }

    /**
     * Reads run one at a time, so a read's time limit counts only its own time: two reads that each take most of the
     * limit, asked at once, are both read, the second not ended as too long while it waited for the first.
     */
    @Test
    void readsAskedAtOnceTakeTurnsAndEachHasItsOwnTimeLimit() throws Exception {
        var r = reader(Duration.ofMinutes(1), Duration.ofSeconds(2));
        r.chatTraits(Path.of("qwen3.gguf"));   // the helper's start isn't the reads' to pay
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> r.chatTraits(Path.of("slow")));
            var b = pool.submit(() -> r.chatTraits(Path.of("slow")));
            ChatTemplates.Read ok = new ChatTemplates.Read(ChatTemplates.TOOLS_NATIVE | ChatTemplates.THINKING, null, true);
            assertEquals(ok, a.get(30, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(ok, b.get(30, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    /** A helper that can't start says nothing of the file, and leaves nothing half-started: the next read starts one. */
    @Test
    void aHelperThatCantStartIsStartedAgainOnTheNextRead() throws Exception {
        Path refuse = java.nio.file.Files.createTempFile("fornax-header-stub", ".refuse");
        try {
            reader = new HeaderReader(Stub.class.getName(), Duration.ofMinutes(1), Duration.ofSeconds(30),
                    FAST.withJvmArgs("-Dfornax.test.stubRefuses=" + refuse));
            ChatTemplates.Read refused = reader.chatTraits(Path.of("qwen3.gguf"));
            assertEquals(ChatTemplates.UNREADABLE, refused.bits());
            assertFalse(refused.kept(), "not about the file");
            assertFalse(reader.running());
            java.nio.file.Files.delete(refuse);
            assertEquals(ChatTemplates.TOOLS_NATIVE | ChatTemplates.THINKING, reader.chatTraits(Path.of("qwen3.gguf")).bits());
        } finally {
            java.nio.file.Files.deleteIfExists(refuse);
        }
    }

    @Test
    void anIdleHelperEnds() throws InterruptedException {
        var r = reader(Duration.ofMillis(300), Duration.ofSeconds(30));
        r.chatTraits(Path.of("qwen3.gguf"));
        long pid = r.pid();
        for (int i = 0; i < 100 && r.running(); i++) Thread.sleep(50);
        assertFalse(r.running(), "ended after its idle time");
        assertTrue(waitForEnd(pid), "its process ended");
        assertEquals(ChatTemplates.TOOLS_NATIVE | ChatTemplates.THINKING, r.chatTraits(Path.of("qwen3.gguf")).bits(),
                "the next read starts a new one");
    }

    @Test
    void aClosedReaderSaysNothingOfTheFile() {
        var r = reader(Duration.ofMinutes(1), Duration.ofSeconds(30));
        r.close();
        ChatTemplates.Read read = r.chatTraits(Path.of("qwen3.gguf"));
        assertEquals(ChatTemplates.UNREADABLE, read.bits());
        assertFalse(read.kept(), "not about the file: read it again later");
    }

    /** The devices are listed in the helper too, under fornax.isolation=process (Devices.list): its JSON comes back. */
    @Test
    void theDevicesAreListedInTheHelper() {
        var r = reader(Duration.ofMinutes(1), Duration.ofSeconds(30));
        String json = r.devices();
        assertEquals("[{\"name\": \"CPU\", \"pid\": " + r.pid() + "}]", json);
        assertNotEquals(ProcessHandle.current().pid(), r.pid());
    }

    /** A listing that crashes the helper says so, of the devices rather than of a header, and the next gets a new one. */
    @Test
    void aListingThatCrashesTheHelperSaysSo() {
        reader = new HeaderReader(Stub.class.getName(), Duration.ofMinutes(1), Duration.ofSeconds(30),
                FAST.withJvmArgs("-Dfornax.test.devicesCrash=true"));
        var x = assertThrows(IllegalStateException.class, reader::devices);
        assertTrue(x.getMessage().startsWith("the helper process reading the devices crashed"), x.getMessage());
        assertFalse(reader.running(), "ended: the next read starts a new one");
        assertEquals(ChatTemplates.TOOLS_NATIVE | ChatTemplates.THINKING, reader.chatTraits(Path.of("qwen3.gguf")).bits());
    }

    /**
     * A listing that hangs (a GPU driver that hangs) ends at the time limit, said of the devices, so a server's /health
     * waits no longer than that.
     */
    @Test
    void aListingThatHangsEndsAtTheTimeLimit() {
        reader = new HeaderReader(Stub.class.getName(), Duration.ofMinutes(1), Duration.ofSeconds(2),
                FAST.withJvmArgs("-Dfornax.test.devicesHang=true"));
        long t0 = System.nanoTime();
        var x = assertThrows(IllegalStateException.class, reader::devices);
        double seconds = (System.nanoTime() - t0) / 1e9;
        assertEquals("reading the devices took longer than 2 s, and the helper process reading it was ended", x.getMessage());
        assertTrue(seconds < 10, "ended at its time limit, not at the hang's end: " + seconds + " s");
    }

    private static boolean waitForEnd(long pid) {
        var p = ProcessHandle.of(pid);
        if (p.isEmpty()) return true;
        try { p.get().onExit().get(10, java.util.concurrent.TimeUnit.SECONDS); return true; }
        catch (Exception e) { return !p.get().isAlive(); }
    }

    /** HeaderService's methods, answered by the file's name: no engine. */
    public static final class Stub implements WorkerService {
        /** Refuses to start while the file {@code fornax.test.stubRefuses} names is there. */
        public Stub(byte[] config) {
            String refuse = System.getProperty("fornax.test.stubRefuses");
            if (refuse != null && java.nio.file.Files.exists(Path.of(refuse))) throw new IllegalStateException("refused to start");
        }

        @Override public byte[] call(String method, byte[] args, Call call, Consumer<byte[]> events) {
            if (method.equals("devices")) {   // no file: a crash or a hang asked for by a property
                if (Boolean.getBoolean("fornax.test.devicesCrash")) Runtime.getRuntime().halt(3);
                if (Boolean.getBoolean("fornax.test.devicesHang")) {
                    try { Thread.sleep(60_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                return new Wire.Out().string("[{\"name\": \"CPU\", \"pid\": " + ProcessHandle.current().pid() + "}]").toBytes();
            }
            Wire.In in = new Wire.In(args);
            String file = in.string();
            switch (file) {
                case "crash" -> Runtime.getRuntime().halt(3);
                case "hang" -> { try { Thread.sleep(60_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
                case "slow" -> { try { Thread.sleep(1_300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
                default -> {}
            }
            return switch (method) {
                case "chatTraits" -> HeaderService.encode(switch (file) {
                    case "bad" -> new ChatTemplates.Read(ChatTemplates.UNREADABLE, "no template", true);
                    case "pid" -> new ChatTemplates.Read(0, Long.toString(ProcessHandle.current().pid()), true);
                    default -> new ChatTemplates.Read(ChatTemplates.TOOLS_NATIVE | ChatTemplates.THINKING, null, true);
                });
                case "kvBytes" -> {
                    int context = in.integer(), sequences = in.integer();
                    boolean full = in.bool();
                    if (file.equals("bad")) yield new Wire.Out().bool(false).string("not a GGUF").toBytes();
                    yield new Wire.Out().bool(true).longValue(full ? context : context / sequences / 2).toBytes();
                }
                default -> throw new IllegalArgumentException(method);
            };
        }
    }

    /**
     * The reader every provider of every runtime shares starts its worker with no runtime's environment edit
     * ({@code Worker.Options.environmentEdit}, #1273): whichever runtime's read starts it, it is the JVM's.
     */
    @Test
    void theSharedReadersWorkerTakesNoRuntimesEnvironment() {
        assertNull(HeaderReader.SHARED.options().environmentEdit());
        assertEquals(org.fornax4j.Worker.Options.DEFAULT, HeaderReader.SHARED.options());
    }
}
