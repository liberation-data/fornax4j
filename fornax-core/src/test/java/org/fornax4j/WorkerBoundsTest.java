package org.fornax4j;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the parent accepts from a worker is bounded ({@link Worker.Options#eventBacklog}, {@link Worker.Options#maxPayload},
 * the error it rebuilds, the classes it rebuilds it as), with {@link BoundsService} sending what an engine never would.
 */
class WorkerBoundsTest {
    static final String SERVICE = BoundsService.class.getName();
    static final Worker.Options FAST = WorkerTest.FAST;

    final List<Worker> workers = new ArrayList<>();

    Worker worker(Worker.Options o) {
        Worker w = new Worker("bounds", o);
        workers.add(w);
        return w;
    }

    @AfterEach
    void closeWorkers() { workers.forEach(Worker::close); }

    static String done(byte[] result) { return new Wire.In(result).string(); }

    /**
     * A caller that falls behind its call's events has the call fail once more than the backlog waits, and what waited
     * is dropped; the worker's other calls and its pings go on meanwhile, and the worker with them.
     */
    @Test
    void aCallerThatFallsBehindItsEventsHasItsCallFailAndTheWorkerGoesOn() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)).withEventBacklog(1 << 20));
        var flooding = w.open(SERVICE, null);
        var other = w.open(SERVICE, null);
        long pid = w.pid();
        var stuck = new CountDownLatch(1);
        var taken = new AtomicInteger();
        int n = 4000, size = 32 << 10;   // 125 MiB in all, under the shared-memory threshold: through the socket
        var call = CompletableFuture.supplyAsync(() -> done(flooding.invoke("flood", new Wire.Out().integer(n).integer(size).toBytes(), null, e -> {
            taken.incrementAndGet();
            try { stuck.await(10, TimeUnit.SECONDS); } catch (InterruptedException x) { Thread.currentThread().interrupt(); }
        })));
        try {
            for (int i = 0; i < 20; i++) {   // two seconds stuck: past the heartbeat's timeout, were pings to wait for it
                assertEquals("ok", new Wire.In(other.invoke("echo", new Wire.Out().string("ok").toBytes())).string(), "another call goes on");
                assertTrue(w.ping().toMillis() < 1000);
                Thread.sleep(100);
            }
        } finally {
            stuck.countDown();
        }
        var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> call.get(30, TimeUnit.SECONDS));
        assertInstanceOf(StreamOverflowException.class, e.getCause());
        assertTrue(e.getCause().getMessage().contains("eventBacklog"), e.getCause().getMessage());
        assertTrue(taken.get() <= 2 + (1 << 20) / size, "what waited was dropped, not handed over: " + taken.get());
        assertEquals(pid, w.pid(), "the worker goes on");
        assertEquals("ok", new Wire.In(flooding.invoke("echo", new Wire.Out().string("ok").toBytes())).string());
    }

    /** An event bigger than the whole backlog fits when none waits: a caller that keeps up is never failed for one. */
    @Test
    void oneEventFitsHoweverBigWhenNoneWaits() {
        Worker w = worker(FAST.withEventBacklog(1 << 10));
        var svc = w.open(SERVICE, null);
        var taken = new AtomicInteger();
        assertEquals("done", done(svc.invoke("flood", new Wire.Out().integer(1).integer(1 << 20).toBytes(), null, e -> {
            taken.incrementAndGet();
            try { Thread.sleep(200); } catch (InterruptedException x) { Thread.currentThread().interrupt(); }   // its result waits meanwhile
        })));
        assertEquals(1, taken.get());
    }

    /** A payload whose frame states more than the limit fails its call, nothing of it is mapped, and its file goes. */
    @Test
    void aPayloadStatedOverTheLimitFailsItsCallAndTheWorkerGoesOn() throws Exception {
        Worker w = worker(FAST.withMaxPayload(1 << 20));
        var svc = w.open(SERVICE, null);
        long pid = w.pid();
        byte[] args = new Wire.Out().integer(64 << 20).longValue(64L << 20).string("wbig").toBytes();
        var e = assertThrows(IllegalStateException.class, () -> svc.invoke("oneOff", args, null, ev -> {}));
        assertTrue(e.getMessage().contains("67108864 bytes, more than the limit of 1048576") && e.getMessage().contains("maxPayload"), e.getMessage());
        assertEquals(pid, w.pid(), "the frame was read whole: the worker goes on");
        assertEquals("ok", new Wire.In(svc.invoke("echo", new Wire.Out().string("ok").toBytes())).string());
        assertFalse(java.nio.file.Files.exists(w.sharedDir().resolve("wbig")), "its file is deleted");
    }

    /** A file of its own bigger than the limit fails its call, whatever size its frame states. */
    @Test
    void aSharedFileOverTheLimitFailsItsCallWhateverItsFrameStates() {
        Worker w = worker(FAST.withMaxPayload(1 << 20));
        var svc = w.open(SERVICE, null);
        long pid = w.pid();
        byte[] args = new Wire.Out().integer(16).longValue(3L << 30).string("wsparse").toBytes();
        var e = assertThrows(IllegalStateException.class, () -> svc.invoke("oneOff", args, null, ev -> {}));
        assertTrue(e.getMessage().contains("3221225472 bytes"), e.getMessage());
        assertEquals(pid, w.pid());
        assertFalse(java.nio.file.Files.exists(w.sharedDir().resolve("wsparse")));
    }

    /** A slot whose payload is over the limit fails its call, and is freed without a copy. */
    @Test
    void aSlotPayloadOverTheLimitFailsItsCall() {
        Worker w = worker(FAST.withMaxPayload(1 << 20));
        var svc = w.open(SERVICE, null);
        long pid = w.pid();
        byte[] args = new Wire.Out().integer(3 << 20).longValue(4L << 20).string("wslot").toBytes();
        var e = assertThrows(IllegalStateException.class, () -> svc.invoke("slot", args, null, ev -> {}));
        assertTrue(e.getMessage().contains("3145728 bytes"), e.getMessage());
        assertEquals(pid, w.pid());
    }

    /** A slot file bigger than any slot is never mapped: nothing after it can be read, and the worker is ended. */
    @Test
    void aSlotBiggerThanAnySlotEndsTheWorker() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        byte[] args = new Wire.Out().integer(16).longValue(Frames.SLOT_MAX * 4).string("whuge").toBytes();
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("slot", args, null, ev -> {}));
        assertTrue(e.getMessage().contains("more than a slot's"), e.getMessage());
    }

    /** A worker's frame may name only the worker's own shared files, never this JVM's. */
    @Test
    void aFrameNamingTheParentsSharedFileEndsTheWorker() {
        Worker w = worker(FAST.withSharedMemoryThreshold(1 << 10));
        var svc = w.open(SERVICE, null);
        svc.invoke("echo", new byte[4 << 10]);   // the parent's first slot, p1, now exists
        assertTrue(java.nio.file.Files.exists(w.sharedDir().resolve("p1")));
        byte[] args = new Wire.Out().integer(16).longValue(-1).string("p1").toBytes();
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("oneOff", args, null, ev -> {}));
        assertTrue(e.getMessage().contains("bad shared file p1"), e.getMessage());
    }

    /** An error that says it has more causes than fit in a heap is read as far as it goes, and cut there. */
    @Test
    void anErrorThatCanNotBeReadIsCutShort() {
        var svc = worker(FAST).open(SERVICE, null);
        byte[] error = new Wire.Out().integer(Integer.MAX_VALUE).toBytes();
        var e = assertThrows(RuntimeException.class, () -> svc.invoke("error", new Wire.Out().bytes(error).toBytes()));
        assertEquals("the worker reported an error that could not be read", e.getMessage());
    }

    /** A huge error is cut to the bounds: its causes, each one's stack, its message and its names. */
    @Test
    void aHugeErrorIsCutToTheBounds() {
        var svc = worker(FAST).open(SERVICE, null);
        int causes = 40, frames = 3000;
        String message = "m".repeat(1 << 20), name = "n".repeat(10_000);
        Wire.Out out = new Wire.Out().integer(causes);
        for (int i = 0; i < causes; i++) {   // the first's message, and each first frame's class name, are long
            out.string(IllegalStateException.class.getName()).string(i == 0 ? message : "cause " + i).integer(frames);
            for (int j = 0; j < frames; j++) out.string(j == 0 ? name : "C").string("run").string("F.java").integer(j);
        }
        var e = assertThrows(IllegalStateException.class, () -> svc.invoke("error", new Wire.Out().bytes(out.toBytes()).toBytes()));
        assertEquals(Frames.MAX_MESSAGE + Frames.CUT.length(), e.getMessage().length());
        assertTrue(e.getMessage().endsWith(Frames.CUT));
        assertEquals(Frames.MAX_STACK, e.getStackTrace().length);
        assertEquals(Frames.MAX_NAME + Frames.CUT.length(), e.getStackTrace()[0].getClassName().length());
        int depth = 0;
        for (Throwable c = e; c != null; c = c.getCause()) depth++;
        assertEquals(Frames.MAX_CAUSES, depth);
    }

    /** An exception of a class that isn't listed arrives as a WorkerException naming it: the class isn't even initialised here. */
    @Test
    void anUnlistedExceptionClassArrivesByNameAndIsNeverInitialisedHere() {
        var svc = worker(FAST).open(SERVICE, null);
        var e = assertThrows(WorkerException.class, () -> svc.invoke("plant", null));
        assertEquals(BoundsService.Planted.class.getName(), e.className());
        assertEquals(BoundsService.Planted.class.getName() + ": a class the parent doesn't rebuild", e.getMessage());
        assertEquals(BoundsService.class.getName(), e.getStackTrace()[0].getClassName(), "with the worker's stack");
        assertNull(System.getProperty("worker.bounds.test.planted"), "its static initialiser never ran in this JVM");
    }

    /**
     * An UncheckedIOException, which can't be made from its message alone, arrives as itself, its IOException cause
     * rebuilt: as the callers that catch it by type expect.
     */
    @Test
    void anUncheckedIOExceptionArrivesAsItselfWithItsCause() {
        var svc = worker(FAST).open(SERVICE, null);
        var e = assertThrows(java.io.UncheckedIOException.class, () -> svc.invoke("unreadable", null));
        assertEquals("java.io.FileNotFoundException: x", e.getMessage());
        assertInstanceOf(java.io.FileNotFoundException.class, e.getCause());
        assertEquals("x", e.getCause().getMessage());
        assertEquals(BoundsService.class.getName(), e.getStackTrace()[0].getClassName(), "with the worker's stack");
    }

    /** One whose cause isn't an IOException, or that has none, still arrives as itself, with an IOException cause. */
    @Test
    void anUncheckedIOExceptionWithAnotherCauseStillArrivesAsItself() {
        var wire = new Wire.Out().integer(2);
        for (String cls : new String[] {java.io.UncheckedIOException.class.getName(), "com.example.Unlisted"})
            wire.string(cls).string("m").integer(0);
        var e = assertInstanceOf(java.io.UncheckedIOException.class, Frames.decodeError(wire.toBytes()));
        var io = assertInstanceOf(java.io.IOException.class, e.getCause());
        assertEquals("com.example.Unlisted", assertInstanceOf(WorkerException.class, io.getCause()).className());

        var alone = new Wire.Out().integer(1).string(java.io.UncheckedIOException.class.getName()).string("m").integer(0);
        e = assertInstanceOf(java.io.UncheckedIOException.class, Frames.decodeError(alone.toBytes()));
        assertEquals("m", e.getMessage());
        assertInstanceOf(java.io.IOException.class, e.getCause());
    }

    /** One an engine module lists ({@link Worker#rebuilds}) arrives as itself. */
    @Test
    void aListedExceptionArrivesAsItself() {
        RuntimeException e = Frames.decodeError(Frames.encodeError(new Listed("x")));
        assertInstanceOf(WorkerException.class, e, "not before it is listed");
        Worker.rebuilds(Listed.class, Listed::new);
        e = Frames.decodeError(Frames.encodeError(new Listed("x")));
        assertInstanceOf(Listed.class, e);
        assertEquals("x", e.getMessage());
    }

    /**
     * An error at the top (a native library that wouldn't load) arrives as a WorkerException caused by it, rebuilt: as
     * the callers that look for a {@link LinkageError} cause expect.
     */
    @Test
    void anErrorAtTheTopArrivesAsTheCauseOfAWorkerException() {
        RuntimeException e = Frames.decodeError(Frames.encodeError(new UnsatisfiedLinkError("no libfoo")));
        var w = assertInstanceOf(WorkerException.class, e);
        assertEquals(UnsatisfiedLinkError.class.getName(), w.className());
        assertEquals(UnsatisfiedLinkError.class.getName() + ": no libfoo", w.getMessage());
        assertInstanceOf(UnsatisfiedLinkError.class, e.getCause());
        assertEquals("no libfoo", e.getCause().getMessage());
        assertEquals(WorkerBoundsTest.class.getName(), e.getStackTrace()[0].getClassName(), "with the worker's stack");
    }

    static final class Listed extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        Listed(String message) { super(message); }
    }

    /**
     * One output line with no newline is read as far as {@link Worker#MAX_LINE} and the rest dropped, and the lines after
     * it are read on: what this JVM keeps of it, and the crash's message, stay small.
     */
    @Test
    void aHugeOutputLineIsCutAndTheLinesAfterItAreRead() {
        var svc = worker(FAST.withEchoOutput(false)).open(SERVICE, null);
        int huge = 32 << 20;
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("shout", new Wire.Out().integer(0).integer(0).integer(huge).toBytes()));
        List<String> out = e.lastOutput();
        assertEquals("after", out.get(out.size() - 2), "the pump went on after the cut line");
        String last = out.getLast();
        assertEquals("y".repeat(Worker.MAX_LINE) + Frames.CUT, last, "the line with no newline is cut");
        assertTrue(e.getMessage().length() < 4 * Worker.MAX_LINE, "the crash's message is small: " + e.getMessage().length());
    }

    /**
     * Lines end as {@link java.io.BufferedReader#readLine} ends them, at a {@code \n}, a {@code \r} or both, however the
     * reads split them; the last needs no line break, and bytes that aren't UTF-8 are replaced, not refused.
     */
    @Test
    void outputLinesEndAsReadLineEndsThem() throws Exception {
        assertEquals(List.of("a", "b", "", "c", "d"), lines("a\rb\r\n\nc\nd", 64, false));
        assertEquals(List.of("a", "b", "", "c", "d"), lines("a\rb\r\n\nc\nd", 64, true));   // a byte at a time
        assertEquals(List.of("", "", ""), lines("\r\r\r", 64, true));
        assertEquals(List.of("x"), lines("x\r", 64, false));
        assertEquals(List.of("abcd" + Frames.CUT, "e"), lines("abcdefgh\r\ne", 4, true));
        var bad = new java.util.ArrayList<String>();
        Worker.readLines(new java.io.ByteArrayInputStream(new byte[] {'a', (byte) 0xff, '\n'}), 64, bad::add);
        assertEquals(List.of("a\ufffd"), bad);
    }

    private static List<String> lines(String text, int max, boolean byteAtATime) throws Exception {
        java.io.InputStream in = new java.io.ByteArrayInputStream(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (byteAtATime) {
            java.io.InputStream all = in;
            in = new java.io.InputStream() {
                @Override public int read() throws java.io.IOException { return all.read(); }
                @Override public int read(byte[] b, int off, int len) throws java.io.IOException { return all.read(b, off, Math.min(len, 1)); }
            };
        }
        List<String> out = new ArrayList<>();
        Worker.readLines(in, max, out::add);
        return out;
    }

    /** Many long lines: each is cut, and the tail kept of them is bounded in bytes too. */
    @Test
    void manyLongOutputLinesKeepTheTailBounded() {
        var svc = worker(FAST.withEchoOutput(false)).open(SERVICE, null);
        var e = assertThrows(WorkerCrashedException.class,
                () -> svc.invoke("shout", new Wire.Out().integer(200).integer(100 << 10).integer(0).toBytes()));
        List<String> out = e.lastOutput();
        assertEquals("after", out.getLast());
        assertTrue(out.stream().allMatch(l -> l.length() <= Worker.MAX_LINE + Frames.CUT.length()), "each line is cut");
        assertTrue(out.stream().mapToLong(String::length).sum() <= Worker.TAIL_CHARS, "the tail is bounded in bytes");
        assertTrue(e.getMessage().length() < Worker.TAIL_CHARS + 1024, "and so is the crash's message: " + e.getMessage().length());
    }

    /**
     * A frame for a call the worker's instance wasn't sent (another instance's) is dropped, and logged by the call's id
     * alone: the other call gets its own answer.
     */
    @Test
    void aFrameForAnotherInstancesCallIsDropped() throws Exception {
        var logged = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var log = java.util.logging.Logger.getLogger(Worker.class.getName());
        var handler = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) { logged.add(r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        log.addHandler(handler);
        try {
            Worker w = worker(FAST);
            var holder = w.open(SERVICE, null);
            var answerer = w.open(SERVICE, null);
            var held = CompletableFuture.supplyAsync(() -> done(holder.invoke("hold", null)));
            long other = Long.parseLong(done(answerer.invoke("answerOther", null)));
            assertEquals("held", held.get(30, TimeUnit.SECONDS), "the other call gets its own answer");
            assertTrue(logged.stream().anyMatch(m -> m.contains("call " + other)), "logged: " + logged);
            assertTrue(logged.stream().noneMatch(m -> m.contains("stray")), "never what it sent: " + logged);
        } finally {
            log.removeHandler(handler);
        }
    }

    @Test
    void theLimitsMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> FAST.withMaxPayload(0));
        assertThrows(IllegalArgumentException.class, () -> FAST.withEventBacklog(0));
        assertEquals(Worker.Options.DEFAULT_MAX_PAYLOAD, FAST.maxPayload());
        assertEquals(Worker.Options.DEFAULT_EVENT_BACKLOG, FAST.eventBacklog());
    }
}
