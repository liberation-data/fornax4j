package org.fornax4j;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The worker process with {@link TestService}: calls, streaming, shared memory, cancel, and recovery from real native
 * crashes (abort, segfault), a hang and the parent's death. No engine, model or GPU.
 */
class WorkerTest {
    static final Worker.Options FAST = Worker.Options.DEFAULT.withBackoff(Duration.ofMillis(50), Duration.ofSeconds(1));
    static final String SERVICE = TestService.class.getName();

    final List<Worker> workers = new ArrayList<>();

    Worker worker(Worker.Options o) {
        Worker w = new Worker("test", o);
        workers.add(w);
        return w;
    }

    @AfterEach
    void closeWorkers() { workers.forEach(Worker::close); }

    static byte[] str(String s) { return new Wire.Out().string(s).toBytes(); }
    static byte[] num(int n) { return new Wire.Out().integer(n).toBytes(); }
    static long pid(Worker.Instance i) { return new Wire.In(i.invoke("pid", null)).longValue(); }

    @Test
    void startsLazilyAndCallsTheService() {
        Worker w = worker(FAST);
        assertFalse(w.isRunning());
        var svc = w.open(SERVICE, null);
        assertTrue(w.isRunning());
        assertEquals("hello", new Wire.In(svc.invoke("echo", str("hello"))).string());
        assertEquals(w.pid(), pid(svc));
        assertNotEquals(ProcessHandle.current().pid(), w.pid());
        assertTrue(w.ping().toMillis() < 1000);
    }

    @Test
    void theWorkersExceptionArrivesAsTheSameClassWithItsStack() {
        var svc = worker(FAST).open(SERVICE, null);
        var e = assertThrows(IllegalArgumentException.class, () -> svc.invoke("throw", str("x")));
        assertEquals("bad argument: x", e.getMessage());
        assertEquals(TestService.class.getName(), e.getStackTrace()[0].getClassName());
        assertThrows(UnsupportedOperationException.class, () -> svc.invoke("nope", null));
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string(), "the service is fine after it threw");
    }

    @Test
    void aFailedModelsWorkerIsEndedAndTheNextCallHasANewOne() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        long first = pid(svc);
        var e = assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        assertTrue(e.getMessage().contains("in a new one"), e.getMessage());
        assertFalse(w.isRunning(), "ended before the call returned");
        assertFalse(ProcessHandle.of(first).map(ProcessHandle::isAlive).orElse(false), "and with it, the memory it held");
        assertTrue(w.nextBackoff().toMillis() > 0, "as after a crash");
        assertNotEquals(first, pid(svc));
        assertEquals(2, w.starts());
    }

    /** A device lost in a worker is its process's: a new process has the device anew, and the caller hears it once. */
    @Test
    void aLostDeviceEndsTheWorkerAndTheNextCallHasANewProcess() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        long first = pid(svc);
        var e = assertThrows(ModelFailedException.class, () -> svc.invoke("deviceLost", null));
        assertEquals(Worker.DEVICE_LOST, e.getMessage(), "the worker's, not this process's");
        assertFalse(e.deviceLost(), "nothing here says to restart the application");
        assertEquals(TestService.DEVICE_LOST, e.getCause().getMessage(), "the backend's words are the cause");
        assertFalse(w.isRunning(), "ended before the call returned");
        assertFalse(ProcessHandle.of(first).map(ProcessHandle::isAlive).orElse(false), "and its process with it");
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string(), "it is loaded again, in a new process");
        assertNotEquals(first, pid(svc));
        assertEquals(2, w.starts());
    }

    /** A load that finds the device lost ends the worker as a failed call does, and says so as the worker's. */
    @Test
    void aLoadThatFindsTheDeviceLostEndsTheWorker() {
        Worker w = worker(FAST);
        long first = pid(w.open(SERVICE, null));
        var e = assertThrows(ModelFailedException.class, () -> w.open(SERVICE, str("lost")));
        assertEquals(Worker.DEVICE_LOST, e.getMessage());
        assertFalse(e.deviceLost());
        assertEquals(TestService.LOAD_LOST, e.getCause().getMessage());
        assertFalse(w.isRunning(), "ended before the load returned");
        assertFalse(ProcessHandle.of(first).map(ProcessHandle::isAlive).orElse(false));
        assertTrue(w.nextBackoff().toMillis() > 0, "as after a crash");
        assertNotEquals(first, pid(w.open(SERVICE, null)));
        assertEquals(2, w.starts());
    }

    /** A model loaded again in a new worker, for a call, that finds the device lost there: it isn't refused for good. */
    @Test
    void aReloadThatFindsTheDeviceLostEndsTheWorkerAndTheNextCallHasANewOne() throws Exception {
        var marker = Files.createTempDirectory("fornax-worker-test").resolve("loaded");
        try {
            Worker w = worker(FAST);
            var svc = w.open(SERVICE, str("lostOnReload:" + marker));
            var other = w.open(SERVICE, null);
            assertThrows(ModelFailedException.class, () -> other.invoke("modelFailed", null));   // ends the first worker
            var e = assertThrows(ModelFailedException.class, () -> svc.invoke("echo", str("x")));
            assertEquals(Worker.DEVICE_LOST, e.getMessage());
            assertFalse(w.isRunning(), "the second worker is ended too");
            assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string(), "loaded in a third");
            assertEquals(3, w.starts());
        } finally {
            Files.deleteIfExists(marker);
            Files.deleteIfExists(marker.getParent());
        }
    }

    /** A pool in this process goes on loading after a worker's device was lost, on a load or a call. */
    @Test
    void aPoolGoesOnLoadingAfterAWorkerLostItsDevice() {
        Worker w = worker(FAST);
        try (var pool = new ModelPool(1000, null, new Stranded())) {
            long first = pid(w.open(SERVICE, null));
            var e = assertThrows(ModelFailedException.class, () -> pool.acquire("a", 100, () -> w.open(SERVICE, str("lost"))));
            assertFalse(e.deviceLost());
            try (var lease = pool.acquire("b", 100, () -> w.open(SERVICE, null))) {
                long second = pid(lease.model());
                assertNotEquals(first, second, "loaded in a new worker process");
                assertThrows(ModelFailedException.class, () -> lease.model().invoke("deviceLost", null));
                assertNotEquals(second, pid(lease.model()), "its next call has a new one");
            }
            try (var lease = pool.acquire("c", 100, () -> w.open(SERVICE, null))) {
                assertEquals("ok", new Wire.In(lease.model().invoke("echo", str("ok"))).string(), "and loads go on");
            }
        }
    }

    /** A worker that crashed as it loaded, after printing the backend's words: its last output isn't this process's failure. */
    @Test
    void aPoolGoesOnLoadingAfterAWorkerCrashedSayingItsDeviceWasLost() {
        Worker w = worker(FAST);
        try (var pool = new ModelPool(1000, null, new Stranded())) {
            var e = assertThrows(WorkerCrashedException.class, () -> pool.acquire("a", 100, () -> w.open(SERVICE, str("lostAbort"))));
            assertTrue(e.getMessage().contains("restart the application"), e.getMessage());
            try (var lease = pool.acquire("b", 100, () -> w.open(SERVICE, null))) {
                assertEquals("ok", new Wire.In(lease.model().invoke("echo", str("ok"))).string(), "loads go on");
            }
        }
    }

    /**
     * A device lost in a worker first, then in this process: the worker's left loads going on, but this process's own
     * stops them, isolated or not. Models loaded and well are lent as before.
     */
    @Test
    void aPoolStopsLoadingWhenItsOwnDeviceIsLostAfterAWorkersWas() {
        Worker w = worker(FAST);
        var loads = new java.util.concurrent.atomic.AtomicInteger();
        try (var pool = new ModelPool(1000, null, new Stranded())) {
            try (var lease = pool.acquire("isolated", 100, () -> w.open(SERVICE, null))) {
                var e = assertThrows(ModelFailedException.class, () -> lease.model().invoke("deviceLost", null));
                assertFalse(e.deviceLost(), "the worker's");
            }
            ModelPoolFailedTest.Fake local;
            try (var lease = pool.acquire("local", 100, ModelPoolFailedTest.Fake::new)) { local = lease.model(); }
            local.failure = TestService.DEVICE_LOST;   // a model in this process: its device is this process's
            for (String key : new String[] {"local", "other", "isolated2"}) {
                var e = assertThrows(ModelFailedException.class, () -> pool.acquire(key, 100, () -> {
                    loads.incrementAndGet();
                    return w.open(SERVICE, null);
                }));
                assertEquals(TestService.DEVICE_LOST, e.getMessage(), key);
                assertTrue(e.deviceLost());
            }
            assertEquals(0, loads.get(), "not one load tried");
            try (var lease = pool.<Worker.Instance>acquire("isolated", 100, () -> { throw new AssertionError("it is loaded"); })) {
                assertEquals("ok", new Wire.In(lease.model().invoke("echo", str("ok"))).string(), "lent as before, in a new worker");
            }
        }
    }

    /** An ordinary failure's message keeps the engine's words, and says what became of the worker. */
    @Test
    void aFailedModelsMessageIsTheEnginesAndTheWorkers() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var e = assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        assertTrue(e.getMessage().startsWith("a computation in this model failed (its worker is ended"), e.getMessage());
        assertFalse(e.deviceLost());
        assertInstanceOf(ModelFailedException.class, e.getCause(), "the worker's own, with where it was thrown");
        assertEquals(TestService.class.getName(), e.getCause().getStackTrace()[0].getClassName());
    }

    /** A worker with a failed model that crashes before it is ended crashed: it wasn't ended. */
    @Test
    void aCrashBeforeTheEndIsACrash() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var other = w.open(SERVICE, null);
        long first = pid(svc);
        var started = new CountDownLatch(1);
        var running = CompletableFuture.supplyAsync(() -> other.invoke("spin", null, null, b -> started.countDown()));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        var old = ProcessHandle.of(first).orElseThrow();
        assertTrue(old.isAlive(), "not ended: another model's call runs");
        old.destroyForcibly();   // a crash in it, as nothing new goes to it
        var e = assertThrows(ExecutionException.class, () -> running.get(20, TimeUnit.SECONDS));
        assertInstanceOf(WorkerCrashedException.class, e.getCause());
        assertFalse(e.getCause().getMessage().contains("was ended"), e.getCause().getMessage());
        assertTrue(e.getCause().getMessage().contains("crashed"), e.getCause().getMessage());
    }

    @Test
    void itsOtherCallsFailAndTheWorkerIsEndedOnce() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, str("lanes:2"), 2);
        var started = new CountDownLatch(1);
        var other = CompletableFuture.supplyAsync(() -> svc.invoke("spin", null, null, b -> started.countDown()));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        var e = assertThrows(java.util.concurrent.CompletionException.class, other::join);
        assertInstanceOf(WorkerCrashedException.class, e.getCause());
        assertTrue(e.getCause().getMessage().contains("a computation in its model failed"), e.getCause().getMessage());
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string());
        assertEquals(2, w.starts());
    }

    @Test
    void besideAnotherModelThatIsIdleTheWorkerIsEnded() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var other = w.open(SERVICE, null);
        long first = pid(other);
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        assertFalse(w.isRunning());
        assertNotEquals(first, pid(other), "as after a crash");
        assertEquals(pid(svc), pid(other));
    }

    @Test
    void besideAnotherModelsCallTheWorkerIsEndedWhenThatReturns() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var other = w.open(SERVICE, null);
        var started = new CountDownLatch(1);
        var running = CompletableFuture.supplyAsync(() -> other.invoke("spin", null, null, b -> started.countDown()));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        long first = w.pid();
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        var old = ProcessHandle.of(first).orElseThrow();
        long second = pid(svc);
        assertNotEquals(first, second, "the failed model's next call is loaded in a new worker, not refused");
        assertTrue(old.isAlive(), "the old one runs the other's call");
        other.cancel();
        assertEquals("stopped", new Wire.In(running.get(20, TimeUnit.SECONDS)).string(), "the other's call is as it would have been");
        old.onExit().get(20, TimeUnit.SECONDS);   // ended once that returned
        assertEquals(second, pid(other), "and the other's next call goes to the new one");
        assertEquals(second, w.pid());
        assertEquals(2, w.starts());
    }

    /**
     * Two models whose calls overlap without end, so their worker is never idle: one fails, and from then on every call
     * of both goes to a new worker, and succeeds. Only the failed model's calls that were in the old one may fail; the old
     * one ends once the other model's call in it returns.
     */
    @Test
    void aWorkerThatIsNeverIdleIsRetiredAndNothingNewIsRefused() throws Exception {
        Worker w = worker(FAST);
        var failing = w.open(SERVICE, str("lanes:3"), 3);
        var steady = w.open(SERVICE, str("lanes:3"), 3);
        long first = pid(steady);
        var spinning = new CountDownLatch(1);   // a call of the steady model that runs throughout: the worker is never idle
        var spin = CompletableFuture.supplyAsync(() -> steady.invoke("spin", null, null, b -> spinning.countDown()));
        assertTrue(spinning.await(20, TimeUnit.SECONDS));

        record Result(boolean failingModel, boolean afterTheFailure, long pid, Throwable error) {}
        var results = new java.util.concurrent.ConcurrentLinkedQueue<Result>();
        var failed = new java.util.concurrent.atomic.AtomicBoolean();
        var stop = new java.util.concurrent.atomic.AtomicBoolean();
        int threads = 4, calls = 5;
        var before = new CountDownLatch(threads);   // each thread has made some calls in the old worker
        var after = new CountDownLatch(threads);    // and some that started after the failure
        var pool = Executors.newFixedThreadPool(threads, Thread.ofPlatform().daemon().factory());
        List<CompletableFuture<Void>> streams = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                var model = t % 2 == 0 ? failing : steady;
                streams.add(CompletableFuture.runAsync(() -> {
                    int old = 0, fresh = 0;
                    while (!stop.get()) {
                        boolean afterTheFailure = failed.get();
                        try {
                            results.add(new Result(model == failing, afterTheFailure, pid(model), null));
                        } catch (RuntimeException e) {
                            results.add(new Result(model == failing, afterTheFailure, -1, e));
                        }
                        if (!afterTheFailure && ++old == calls) before.countDown();
                        if (afterTheFailure && ++fresh == calls) after.countDown();
                    }
                }, pool));
            }
            assertTrue(before.await(20, TimeUnit.SECONDS));
            assertThrows(ModelFailedException.class, () -> failing.invoke("modelFailed", null));   // mid-stream
            failed.set(true);
            assertTrue(after.await(20, TimeUnit.SECONDS), "calls after the failure go on: " + results.size() + " calls");
        } finally {
            stop.set(true);
            for (var s : streams) s.get(20, TimeUnit.SECONDS);
            pool.shutdown();
        }

        long second = w.pid();
        assertNotEquals(first, second);
        for (Result r : results) {
            if (r.afterTheFailure()) {
                assertNull(r.error(), "nothing after the failure is refused");
                assertEquals(second, r.pid(), "every call after the failure goes to the new worker");
            } else if (r.error() != null) {
                assertTrue(r.failingModel(), "only the failed model's calls in flight may fail: " + r.error());
                assertInstanceOf(WorkerCrashedException.class, r.error());
            }
        }
        var old = ProcessHandle.of(first).orElseThrow();
        assertTrue(old.isAlive(), "the steady model's call still runs in the old worker");
        steady.cancel(); // stops the spin; the other calls are done
        assertEquals("stopped", new Wire.In(spin.get(20, TimeUnit.SECONDS)).string(), "it wasn't cut off");
        old.onExit().get(20, TimeUnit.SECONDS);   // and the old worker ends
        assertEquals(second, w.pid());
        assertEquals(2, w.starts());
    }

    /** Closing the worker stops a retired one too, whose calls fail as any other's do on a close. */
    @Test
    void closingTheWorkerStopsARetiredOne() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var other = w.open(SERVICE, null);
        long first = pid(svc);
        var started = new CountDownLatch(1);
        var running = CompletableFuture.supplyAsync(() -> other.invoke("spin", null, null, b -> started.countDown()));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        long second = pid(svc);
        var old = ProcessHandle.of(first).orElseThrow();
        assertTrue(old.isAlive());
        w.close();
        assertFalse(old.isAlive(), "stopped by the close");
        assertFalse(ProcessHandle.of(second).map(ProcessHandle::isAlive).orElse(false));
        var e = assertThrows(ExecutionException.class, () -> running.get(20, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, e.getCause());
        assertTrue(e.getCause().getMessage().contains("was closed"), e.getCause().getMessage());
    }

    /** A load is in no call, and must not be cut off either; and nothing need come after it for the worker to be ended. */
    @Test
    void besideAnotherModelsLoadTheWorkerIsEndedWhenThatIsDone() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        long first = pid(svc);
        var loading = CompletableFuture.supplyAsync(() -> w.open(SERVICE, str("slow")));
        Thread.sleep(300);
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        var old = ProcessHandle.of(first).orElseThrow();
        assertTrue(old.isAlive());
        var loaded = loading.get(20, TimeUnit.SECONDS);
        old.onExit().get(20, TimeUnit.SECONDS);
        assertFalse(w.isRunning());
        assertEquals("ok", new Wire.In(loaded.invoke("echo", str("ok"))).string());
    }

    /**
     * A call whose load in the worker was all that ran beside the failure goes on to a new worker: the retired one is
     * ended once the load is done, not left until that call returns.
     */
    @Test
    void aCallsLoadInARetiredWorkerDoesntKeepItUntilTheCallReturns() throws Exception {
        Worker w = worker(FAST);
        var other = w.open(SERVICE, str("slow"));
        var svc = w.open(SERVICE, null);
        assertThrows(WorkerCrashedException.class, () -> svc.invoke("exit", null));
        long second = pid(svc);   // other isn't loaded in this one yet: its next call loads it
        var started = new CountDownLatch(1);
        var spin = CompletableFuture.supplyAsync(() -> other.invoke("spin", null, null, b -> started.countDown()));
        Thread.sleep(300);   // other is loading in the second worker
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        var old = ProcessHandle.of(second).orElseThrow();
        assertTrue(started.await(20, TimeUnit.SECONDS), "other's call runs in a third worker");
        assertNotEquals(second, w.pid());
        old.onExit().get(20, TimeUnit.SECONDS);   // while that call still runs
        assertFalse(spin.isDone());
        other.cancel();
        assertEquals("stopped", new Wire.In(spin.get(20, TimeUnit.SECONDS)).string());
    }

    /** A retirement counts as one crash, for the backoff: not again when the retired worker ends. */
    @Test
    void aRetiredWorkerIsCountedAsACrashOnce() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var other = w.open(SERVICE, null);
        long first = pid(svc);
        var started = new CountDownLatch(1);
        var running = CompletableFuture.supplyAsync(() -> other.invoke("spin", null, null, b -> started.countDown()));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        assertEquals(Duration.ofMillis(50), w.nextBackoff(), "counted once, when retired");
        other.cancel();
        running.get(20, TimeUnit.SECONDS);   // a call that returned: the crashes in a row are reset
        ProcessHandle.of(first).ifPresent(p -> p.onExit().join());
        for (Thread t : Thread.getAllStackTraces().keySet())
            if (t.getName().equals("fornax-worker-end-test")) t.join(20_000);   // its end has been accounted for
        assertEquals(Duration.ZERO, w.nextBackoff(), "and not again when it ended");
    }

    /**
     * A second model that fails in a retired worker is noted there, not in the new one: the new one goes on, and the old
     * one ends once the other model's call returns, not kept by the second's own calls, which fail with it.
     */
    @Test
    void aSecondModelThatFailsInARetiredWorkerDoesntKeepItOrRetireTheNewOne() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var two = w.open(SERVICE, str("lanes:2"), 2);
        var other = w.open(SERVICE, null);
        long first = pid(svc);
        var otherStarted = new CountDownLatch(1);
        var otherSpin = CompletableFuture.supplyAsync(() -> other.invoke("spin", null, null, b -> otherStarted.countDown()));
        var twoStarted = new CountDownLatch(1);
        var twoSpin = CompletableFuture.supplyAsync(() -> two.invoke("spin", null, null, b -> twoStarted.countDown()));
        assertTrue(otherStarted.await(20, TimeUnit.SECONDS));
        assertTrue(twoStarted.await(20, TimeUnit.SECONDS));
        var twoFails = CompletableFuture.supplyAsync(() -> two.invoke("modelFailsLater", null));
        Thread.sleep(200);   // sent: it fails 500 ms after it starts, once the worker has been retired
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        long second = pid(svc);   // starts the new one
        assertNotEquals(first, second);
        var e = assertThrows(ExecutionException.class, () -> twoFails.get(20, TimeUnit.SECONDS));
        assertInstanceOf(ModelFailedException.class, e.getCause());
        assertEquals(second, w.pid(), "the new worker isn't retired for a failure in the old one");
        assertEquals(second, pid(two), "the second model's next call goes to the new one");
        var old = ProcessHandle.of(first).orElseThrow();
        assertTrue(old.isAlive(), "the other model's call runs in it");
        other.cancel();
        assertEquals("stopped", new Wire.In(otherSpin.get(20, TimeUnit.SECONDS)).string());
        old.onExit().get(20, TimeUnit.SECONDS);   // the second model's spin doesn't keep it
        var spun = assertThrows(ExecutionException.class, () -> twoSpin.get(20, TimeUnit.SECONDS));
        assertInstanceOf(WorkerCrashedException.class, spun.getCause(), "it failed with the worker");
        assertEquals(2, w.starts());
    }

    /** A new worker that is retired while an old one still is: each ends when its own other calls have returned. */
    @Test
    void twoRetiredWorkersEachEndWhenTheirOwnCallsReturn() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var other1 = w.open(SERVICE, null);
        var other2 = w.open(SERVICE, null);
        long first = pid(svc);
        var started1 = new CountDownLatch(1);
        var spin1 = CompletableFuture.supplyAsync(() -> other1.invoke("spin", null, null, b -> started1.countDown()));
        assertTrue(started1.await(20, TimeUnit.SECONDS));
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        var started2 = new CountDownLatch(1);
        var spin2 = CompletableFuture.supplyAsync(() -> other2.invoke("spin", null, null, b -> started2.countDown()));
        assertTrue(started2.await(20, TimeUnit.SECONDS));
        long second = w.pid();
        assertNotEquals(first, second);
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));   // in the second worker
        var a = ProcessHandle.of(first).orElseThrow();
        var b = ProcessHandle.of(second).orElseThrow();
        long third = pid(svc);
        assertNotEquals(first, third);
        assertNotEquals(second, third);
        assertTrue(a.isAlive() && b.isAlive());
        other2.cancel();
        assertEquals("stopped", new Wire.In(spin2.get(20, TimeUnit.SECONDS)).string());
        b.onExit().get(20, TimeUnit.SECONDS);
        assertTrue(a.isAlive(), "the first still runs its call");
        other1.cancel();
        assertEquals("stopped", new Wire.In(spin1.get(20, TimeUnit.SECONDS)).string());
        a.onExit().get(20, TimeUnit.SECONDS);
        assertEquals(third, w.pid());
        assertEquals(3, w.starts());
    }

    @Test
    void besideAnotherModelsCloseTheWorkerIsEndedWhenThatIsDone() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var other = w.open(SERVICE, str("slowClose"));
        var old = ProcessHandle.of(pid(svc)).orElseThrow();
        var closing = CompletableFuture.runAsync(other::close);
        Thread.sleep(300);
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        assertFalse(w.isRunning(), "retired: nothing new goes to it");
        assertTrue(old.isAlive(), "not ended under the free");
        closing.get(20, TimeUnit.SECONDS);
        old.onExit().get(20, TimeUnit.SECONDS);   // ended once the free is done
    }

    /** So that what a busy worker can come to hold of failed models is bounded by what it already has. */
    @Test
    void noModelIsLoadedInARetiredWorker() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var other = w.open(SERVICE, null);
        long first = pid(svc);
        var started = new CountDownLatch(1);
        var running = CompletableFuture.supplyAsync(() -> other.invoke("spin", null, null, b -> started.countDown()));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        var loaded = w.open(SERVICE, null);
        assertNotEquals(first, pid(loaded), "loaded in a new worker");
        var old = ProcessHandle.of(first).orElseThrow();
        assertTrue(old.isAlive());
        other.cancel();
        running.get(20, TimeUnit.SECONDS);
        old.onExit().get(20, TimeUnit.SECONDS);
    }

    /** The other model's call has found the worker when it is ended: it goes to the next one. */
    @Test
    void aCallThatWasStartingIsNotCutOff() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var other = w.open(SERVICE, null);
        long first = pid(other);
        var found = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        var caller = new AtomicReference<Thread>();
        var ready = new CountDownLatch(1);
        var call = CompletableFuture.supplyAsync(() -> {
            caller.set(Thread.currentThread());
            ready.countDown();
            try { go.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            return pid(other);
        });
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        var failed = new CountDownLatch(1);
        w.at = where -> {
            if (!where.equals("found") || Thread.currentThread() != caller.get() || once.getAndSet(true)) return;
            found.countDown();
            try { failed.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        };
        go.countDown();
        assertTrue(found.await(5, TimeUnit.SECONDS));
        w.at = new java.util.function.Consumer<>() {
            @Override public void accept(String where) {   // the worker is marked as ending, and lives: the call must not go to it
                if (where.equals("ending")) {
                    failed.countDown();
                    try { Thread.sleep(300); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                }
            }
        };
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        assertNotEquals(first, call.get(20, TimeUnit.SECONDS));
    }

    /** Nor does a load or a ping go to a worker that is being ended. */
    @Test
    void nothingIsStartedInAWorkerThatIsEnding() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        long first = pid(svc);
        var loaded = new AtomicReference<CompletableFuture<Long>>();
        w.at = where -> {
            if (!where.equals("ending") || loaded.get() != null) return;
            loaded.set(CompletableFuture.supplyAsync(() -> pid(w.open(SERVICE, null))));
            try { Thread.sleep(500); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            assertFalse(loaded.get().isDone());
        };
        assertThrows(ModelFailedException.class, () -> svc.invoke("modelFailed", null));
        assertNotEquals(first, loaded.get().join());
    }

    /** Many calls of one model while another fails again and again: none is cut off by the worker's end. */
    @Test
    void noCallIsCutOff() throws Exception {
        Worker w = worker(FAST.withBackoff(Duration.ofMillis(1), Duration.ofMillis(1)));
        var bad = w.open(SERVICE, null);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        List<CompletableFuture<Integer>> all = new ArrayList<>();
        List<Worker.Instance> goods = new ArrayList<>();
        for (int c = 0; c < 4; c++) goods.add(w.open(SERVICE, null));
        for (var good : goods) all.add(CompletableFuture.supplyAsync(() -> {
            int n = 0;
            for (; System.nanoTime() < until; n++) {
                good.invoke("echo", str("ok"));   // throws if it is cut off
                java.util.concurrent.locks.LockSupport.parkNanos(ThreadLocalRandom.current().nextInt(300_000));
            }
            return n;
        }, Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory())));
        int ended = 0;
        while (System.nanoTime() < until) {
            try { bad.invoke("modelFailed", null); fail(); }
            catch (ModelFailedException e) { ended++; }
            Thread.sleep(1);
        }
        int n = 0;
        for (var c : all) n += c.get(30, TimeUnit.SECONDS);
        assertTrue(n > 100 && w.starts() > 5, n + " calls, " + w.starts() + " workers, " + ended + " failures");
    }

    /** An interrupted caller is told what its call came to, and stays interrupted. */
    @Test
    void anInterruptDoesntReplaceTheFailure() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var out = new AtomicReference<Throwable>();
        var still = new AtomicReference<Boolean>();
        Thread t = Thread.ofPlatform().start(() -> {
            try { svc.invoke("modelFailsLater", null); } catch (Throwable e) { out.set(e); }
            still.set(Thread.currentThread().isInterrupted());
        });
        Thread.sleep(250);
        t.interrupt();
        t.join(20_000);
        assertInstanceOf(ModelFailedException.class, out.get());
        assertTrue(still.get());
        assertFalse(w.isRunning());
    }

    /** A consumer's own ModelFailedException is about some other model: this one's worker is as good as before. */
    @Test
    void aConsumersModelFailedDoesntEndTheWorker() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        long first = pid(svc);
        var mine = new ModelFailedException("another model");
        assertSame(mine, assertThrows(ModelFailedException.class, () -> svc.invoke("stream", num(3), null, b -> { throw mine; })));
        assertEquals(first, pid(svc));
        assertTrue(w.isRunning());
    }

    /** A consumer that threw first doesn't hide it. */
    @Test
    void aConsumersExceptionDoesntHideAFailedModel() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var consumers = new IllegalArgumentException("consumer");
        var e = assertThrows(ModelFailedException.class,
                () -> svc.invoke("streamThenModelFailed", null, null, b -> { throw consumers; }));
        assertSame(consumers, e.getCause().getSuppressed()[0], "nor is it lost");
        assertFalse(w.isRunning());
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string());
    }

    @Test
    void aServiceThatFailsToOpenFailsOpen() {
        Worker w = worker(FAST);
        var e = assertThrows(IllegalStateException.class, () -> w.open(SERVICE, str("fail")));
        assertEquals("bad config", e.getMessage());
        assertEquals("ok", new Wire.In(w.open(SERVICE, null).invoke("echo", str("ok"))).string());
    }

    @Test
    void eventsStreamInOrderBeforeTheResult() {
        var svc = worker(FAST).open(SERVICE, null);
        List<Integer> got = new ArrayList<>();
        byte[] r = svc.invoke("stream", num(1000), null, b -> got.add(new Wire.In(b).integer()));
        assertEquals("done", new Wire.In(r).string());
        assertEquals(1000, got.size());
        for (int i = 0; i < 1000; i++) assertEquals(i, got.get(i));
    }

    @Test
    void aConsumerThatThrowsStopsTheCallAndItsExceptionSurfaces() {
        var svc = worker(FAST).open(SERVICE, null);
        var boom = new IllegalStateException("consumer failed");
        var e = assertThrows(IllegalStateException.class, () -> svc.invoke("spin", null, null, b -> { throw boom; }));
        assertSame(boom, e);
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string());
    }

    @Test
    void largePayloadsGoThroughSharedMemoryBothWays() throws Exception {
        Worker w = worker(FAST.withSharedMemoryThreshold(1024));
        var svc = w.open(SERVICE, null);
        long sentBefore = Frames.SHARED_PAYLOADS.get();
        byte[] big = TestService.pattern(8 << 20);
        assertArrayEquals(big, svc.invoke("echo", big));                       // 8 MB there and back
        assertArrayEquals(TestService.pattern(3 << 20), svc.invoke("big", num(3 << 20)));
        assertEquals(sentBefore + 1, Frames.SHARED_PAYLOADS.get(), "the parent sent one payload through shared memory");
        assertEquals(2, new Wire.In(svc.invoke("sharedPayloads", null)).longValue(), "and the worker two");
        for (int i = 0; i < 20; i++) assertArrayEquals(big, svc.invoke("echo", big));
        try (var files = Files.list(w.sharedDir())) {
            assertEquals(2, files.count(), "one slot each way, reused for every payload");
        }
        assertEquals("small", new Wire.In(svc.invoke("echo", str("small"))).string());
    }

    /**
     * A reply whose write fails with something other than an IOException, as writing a shared-memory slot does on a
     * full /dev/shm (the fault arrives as an InternalError): the call fails at once rather than waiting forever.
     */
    @Test
    void aReplyThatFailsToWriteFailsTheCallInsteadOfHanging() throws Exception {
        Worker w = worker(FAST.withSharedMemoryThreshold(1024));
        var svc = w.open(SERVICE, null);
        assertArrayEquals(TestService.pattern(512 << 10), svc.invoke("big", num(512 << 10)));  // maps the worker's slot
        try (var files = Files.list(w.sharedDir())) {
            for (var slot : files.filter(p -> p.getFileName().toString().startsWith("w")).toList()) {
                try (var fc = java.nio.channels.FileChannel.open(slot, java.nio.file.StandardOpenOption.WRITE)) {
                    fc.truncate(4096);  // the slot's state survives; writing the payload past it faults
                }
            }
        }
        var e = assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> assertThrows(RuntimeException.class, () -> svc.invoke("big", num(512 << 10))));
        System.out.println(e);
        assertTrue(e.getMessage().contains("InternalError"), "the failure travels back as an error: " + e);
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string(), "the worker still answers");
        assertEquals(1, w.starts());
    }

    @Test
    void concurrentLargePayloadsUseSeveralSlotsAndFilesOfTheirOwn() throws Exception {
        Worker w = worker(FAST.withSharedMemoryThreshold(1024));
        List<Worker.Instance> svcs = new ArrayList<>();
        for (int i = 0; i < 8; i++) svcs.add(w.open(SERVICE, null));
        List<CompletableFuture<Void>> all = new ArrayList<>();
        for (int i = 0; i < svcs.size(); i++) {
            var svc = svcs.get(i);
            byte[] mine = TestService.pattern((1 << 20) * (i + 1) + i);   // sizes that grow, so slots get replaced
            all.add(CompletableFuture.runAsync(() -> {
                for (int j = 0; j < 10; j++) assertArrayEquals(mine, svc.invoke("echo", mine));
            }));
        }
        for (var f : all) f.get(120, TimeUnit.SECONDS);
        try (var files = Files.list(w.sharedDir())) {
            long n = files.count();
            assertTrue(n <= 2 * Frames.MAX_SLOTS, n + " files left: the one-off ones should be deleted");
        }
    }

    @Test
    void cancelStopsTheCallInTheWorker() {
        var svc = worker(FAST).open(SERVICE, null);
        byte[] r = svc.invoke("spin", null, null, started -> svc.cancel());
        assertEquals("stopped", new Wire.In(r).string());
    }

    /** What an isolated model does: a parent ModelThread whose native cancel is the instance's. */
    @Test
    void throughAModelThreadCancelAndFuturesWorkAsInProcess() throws Exception {
        var svc = worker(FAST).open(SERVICE, null);
        try (var model = new ModelThread("isolated", svc::close, svc::cancel, null)) {
            var started = new CompletableFuture<Void>();
            CompletableFuture<byte[]> f = model.submit(c -> svc.invoke("spin", null, c, b -> started.complete(null)));
            started.get(30, TimeUnit.SECONDS);
            model.cancel();
            assertEquals("stopped", new Wire.In(f.get(30, TimeUnit.SECONDS)).string());

            var started2 = new CompletableFuture<Void>();
            CompletableFuture<byte[]> g = model.submit(c -> svc.invoke("spin", null, c, b -> started2.complete(null)));
            started2.get(30, TimeUnit.SECONDS);
            g.cancel(true);
            assertThrows(CancellationException.class, g::join);
            // the worker's call stopped too: the next one runs at once
            assertEquals("next", new Wire.In(model.submit(c -> svc.invoke("echo", str("next"), c, null)).get(30, TimeUnit.SECONDS)).string());
        }
    }

    /**
     * A cancel that reaches the worker before its call has started there (it was cancelled as it was sent) still
     * stops the call the way the engine's own cancel does, as in-process: the result, not a CancellationException.
     */
    @Test
    void aCancelThatArrivesBeforeTheWorkerStartsTheCallStillReturnsItsResult() {
        var svc = worker(FAST).open(SERVICE, null);
        try (var model = new ModelThread("isolated", svc::close, svc::cancel, null)) {
            for (int i = 0; i < 20; i++) {
                byte[] r = model.run(c -> { c.cancel(); return svc.invoke("spin", null, c, null); });
                assertEquals("stopped", new Wire.In(r).string(), "round " + i);
            }
        }
    }

    /**
     * What an isolated model with slots does: an instance with lanes, under a parent ModelThread with as many, whose
     * per-call cancel is the instance's. Both spins start together (one lane would hold the second back until the first
     * stopped), and cancelling one leaves the other running.
     */
    @Test
    void anInstanceWithLanesRunsItsCallsTogetherAndStopsEachOnItsOwn() throws Exception {
        var svc = worker(FAST).open(SERVICE, str("lanes:2"), 2);
        assertEquals(2, svc.lanes());
        try (var model = new ModelThread("isolated", 2, svc::close, svc::cancel)) {
            var aStarted = new CompletableFuture<Void>();
            var bStarted = new CompletableFuture<Void>();
            CompletableFuture<byte[]> a = model.submit(c -> svc.invoke("spin", null, c, x -> aStarted.complete(null)));
            CompletableFuture<byte[]> b = model.submit(c -> svc.invoke("spin", null, c, x -> bStarted.complete(null)));
            CompletableFuture.allOf(aStarted, bStarted).get(30, TimeUnit.SECONDS);

            a.cancel(true);
            assertThrows(CancellationException.class, a::join);
            // a's call stopped in the worker, so its lane is free while b still spins
            assertEquals("free", new Wire.In(model.submit(c -> svc.invoke("echo", str("free"), c, null)).get(30, TimeUnit.SECONDS)).string());
            assertFalse(b.isDone(), "the other call runs on");

            model.cancel();
            assertEquals("stopped", new Wire.In(b.get(30, TimeUnit.SECONDS)).string());
        }
    }

    /** A cancel before the call is sent reaches it through the per-call cancel, as with one lane through the instance's. */
    @Test
    void onAnInstanceWithLanesACancelBeforeTheCallIsSentStillStopsIt() {
        var svc = worker(FAST).open(SERVICE, str("lanes:2"), 2);
        try (var model = new ModelThread("isolated", 2, svc::close, svc::cancel)) {
            for (int i = 0; i < 20; i++) {
                byte[] r = model.run(c -> { c.cancel(); return svc.invoke("spin", null, c, null); });
                assertEquals("stopped", new Wire.In(r).string(), "round " + i);
            }
        }
    }

    /** Closing an instance with lanes stops every call in flight, and frees it once they have returned. */
    @Test
    void closingAnInstanceWithLanesStopsEveryCallInFlight() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, str("lanes:2"), 2);
        var started = new CountDownLatch(2);
        List<CompletableFuture<byte[]>> spins = new ArrayList<>();
        for (int i = 0; i < 2; i++)
            spins.add(CompletableFuture.supplyAsync(() -> svc.invoke("spin", null, null, x -> started.countDown())));
        assertTrue(started.await(30, TimeUnit.SECONDS));
        svc.close();
        for (var f : spins) assertEquals("stopped", new Wire.In(f.get(30, TimeUnit.SECONDS)).string());
        assertThrows(IllegalStateException.class, () -> svc.invoke("echo", null));
    }

    @Test
    void lanesMustBeAtLeastOne() {
        assertThrows(IllegalArgumentException.class, () -> worker(FAST).open(SERVICE, null, 0));
    }

    // ---- crashes ----

    /** A crash with several calls in flight on an instance with lanes fails all of them; the next call reloads it. */
    @Test
    void aCrashFailsEveryCallInFlightOnAnInstanceWithLanes() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, str("lanes:2"), 2);
        long first = pid(svc);
        var started = new CompletableFuture<Void>();
        CompletableFuture<byte[]> spin = CompletableFuture.supplyAsync(() -> svc.invoke("spin", null, null, x -> started.complete(null)));
        started.get(30, TimeUnit.SECONDS);
        assertThrows(WorkerCrashedException.class, () -> svc.invoke("abort", null));
        var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> spin.get(30, TimeUnit.SECONDS));
        assertInstanceOf(WorkerCrashedException.class, e.getCause());
        assertNotEquals(first, pid(svc), "the next call started a new worker");
    }

    /** kill() ends the running process: the call in flight fails as in a crash, the next starts a new one; with none running it does nothing. */
    @Test
    void killEndsTheRunningWorkerAsACrashWould() throws Exception {
        Worker w = worker(FAST);
        w.kill();   // none running yet: nothing to kill
        var svc = w.open(SERVICE, null);
        long first = pid(svc);
        var started = new CompletableFuture<Void>();
        CompletableFuture<byte[]> spin = CompletableFuture.supplyAsync(() -> svc.invoke("spin", null, null, x -> started.complete(null)));
        started.get(30, TimeUnit.SECONDS);
        w.kill();
        var e = assertThrows(ExecutionException.class, () -> spin.get(30, TimeUnit.SECONDS));
        assertInstanceOf(WorkerCrashedException.class, e.getCause());
        assertEquals(first, ((WorkerCrashedException) e.getCause()).pid());
        assertNotEquals(first, pid(svc), "the next call started a new worker");
        assertEquals(2, w.starts());
        w.close();
        w.kill();   // closed: nothing to kill
        assertFalse(w.isRunning());
    }

    @Test
    void anAbortFailsTheCallAndTheNextCallRestartsTheWorker() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        long first = pid(svc);
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("abort", null));
        System.out.println(e.getMessage());
        assertEquals(first, e.pid());
        assertEquals(6, e.signal().orElseThrow(), "SIGABRT");
        assertTrue(e.getMessage().contains("SIGABRT"), e.getMessage());
        assertFalse(w.isRunning());
        assertFalse(ProcessHandle.of(first).map(ProcessHandle::isAlive).orElse(false), "the crashed worker is gone");

        assertEquals("again", new Wire.In(svc.invoke("echo", str("again"))).string());  // reopened in a new worker
        assertNotEquals(first, pid(svc));
        assertEquals(2, w.starts());
    }

    @Test
    void aSegfaultInNativeCodeFailsTheCallAndTheNextCallRestartsTheWorker() {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        long first = pid(svc);
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("segv", null));
        System.out.println(e.getMessage());
        assertEquals("SIGSEGV", e.fatalSignal(), e.getMessage());
        assertNotEquals(0, e.exitCode(), "the JVM's crash handler ends the process (exit 1, as core dumps are off)");
        assertTrue(e.getMessage().contains("SIGSEGV"), e.getMessage());
        assertFalse(e.lastOutput().isEmpty());

        assertEquals("again", new Wire.In(svc.invoke("echo", str("again"))).string());
        assertNotEquals(first, pid(svc));
    }

    @Test
    void anExitIsACrashToo() {
        var svc = worker(FAST).open(SERVICE, null);
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("exit", null));
        assertEquals(3, e.exitCode());
        assertTrue(e.signal().isEmpty());
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string());
    }

    @Test
    void aCrashFailsEveryCallInFlightAndEveryInstanceReloads() throws Exception {
        Worker w = worker(FAST);
        var spinner = w.open(SERVICE, null);
        var crasher = w.open(SERVICE, null);
        var started = new CompletableFuture<Void>();
        var inFlight = CompletableFuture.supplyAsync(() -> spinner.invoke("spin", null, null, b -> started.complete(null)));
        started.get(30, TimeUnit.SECONDS);
        assertThrows(WorkerCrashedException.class, () -> crasher.invoke("abort", null));
        var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> inFlight.get(30, TimeUnit.SECONDS));
        assertInstanceOf(WorkerCrashedException.class, e.getCause());

        assertEquals("a", new Wire.In(spinner.invoke("echo", str("a"))).string());
        assertEquals("b", new Wire.In(crasher.invoke("echo", str("b"))).string());
        assertEquals(pid(spinner), pid(crasher), "both reopened in the one new worker");
        assertEquals(2, w.starts());
    }

    @Test
    void aServiceThatCrashesAsItOpensFailsOpenWithoutTakingThisJvm() {
        Worker w = worker(FAST);
        var e = assertThrows(WorkerCrashedException.class, () -> w.open(SERVICE, str("abort")));
        assertEquals(6, e.signal().orElseThrow());
        assertEquals("ok", new Wire.In(w.open(SERVICE, null).invoke("echo", str("ok"))).string());
    }

    @Test
    void restartsBackOff() {
        Worker w = worker(Worker.Options.DEFAULT.withBackoff(Duration.ofMillis(400), Duration.ofSeconds(5)));
        var svc = w.open(SERVICE, null);
        assertThrows(WorkerCrashedException.class, () -> svc.invoke("abort", null));
        long start = System.nanoTime();
        assertThrows(WorkerCrashedException.class, () -> svc.invoke("abort", null));   // waited 400 ms first
        long firstRestart = (System.nanoTime() - start) / 1_000_000;
        start = System.nanoTime();
        svc.invoke("echo", null);                                                     // waited 800 ms: two in a row
        long secondRestart = (System.nanoTime() - start) / 1_000_000;
        assertTrue(firstRestart >= 380, "restarted after " + firstRestart + " ms");
        assertTrue(secondRestart >= 780, "restarted after " + secondRestart + " ms");
        assertEquals(Duration.ZERO, w.nextBackoff(), "a success resets the backoff");
        assertThrows(WorkerCrashedException.class, () -> svc.invoke("abort", null));
        // The crash is counted before the call fails, so this is exact: 400 ms, not the 1600 ms of three in a row.
        // Checked as state rather than timed, since a loaded machine's JVM starts vary by seconds.
        assertEquals(Duration.ofMillis(400), w.nextBackoff(), "a crash after a success backs off from the start again");
        svc.invoke("echo", null);
    }

    /**
     * A worker stopped (SIGSTOP) during a call is killed once it misses the heartbeat timeout, and the call fails
     * saying so. It is stopped while the call is in flight on it, so the call is the stopped worker's. Stopped first and
     * called after, as this test was, a slow stop on a loaded machine let the heartbeat restart the worker before the
     * call went out, and a new worker answered it (#1453); the pause here is that slow stop.
     */
    @Test
    void aWorkerThatStopsAnsweringIsKilled() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)));
        var svc = w.open(SERVICE, null);
        long pid = pid(svc);
        var stopped = new java.util.concurrent.atomic.AtomicInteger(-1);
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("spin", null, null, started -> {
            try {
                stopped.set(new ProcessBuilder("kill", "-STOP", Long.toString(pid)).start().waitFor());
            } catch (Exception x) {
                throw new IllegalStateException(x);
            }
            pause(1500);
        }));
        assertEquals(0, stopped.get(), "kill -STOP " + pid);
        assertEquals(1, w.starts(), "the call ran on the worker that was stopped");
        assertTrue(e.getMessage().contains("stopped answering"), e.getMessage());
        assertEquals(9, e.signal().orElseThrow());
        assertEquals("ok", new Wire.In(svc.invoke("echo", str("ok"))).string());
    }

    /** The worker's reader answers pings while a call keeps the service busy for longer than the timeout. */
    @Test
    void aWorkerBusyInALongCallIsNotKilled() {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)));
        var svc = w.open(SERVICE, null);
        long pid = pid(svc);
        byte[] r = svc.invoke("spin", null, null, started ->
                CompletableFuture.delayedExecutor(3, TimeUnit.SECONDS).execute(svc::cancel));
        assertEquals("stopped", new Wire.In(r).string());
        assertEquals(pid, pid(svc), "the same worker, three heartbeat timeouts later");
        assertEquals(1, w.starts());
    }

    /** A call that takes longer to copy than the timeout: the worker is heard from after it, and it wasn't silent. */
    @Test
    void aLongCopyDoesntKillTheWorker() {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)));
        var svc = w.open(SERVICE, null);
        w.beforeCopy = p -> { if (p != null) pause(3000); };
        assertEquals("a", new Wire.In(svc.invoke("echo", str("a"))).string());
        assertEquals(1, w.starts());
    }

    /** A copy on a caller's thread holds up nothing else: pings and another call's cancel go out meanwhile. */
    @Test
    void aPingAndACancelGoOutWhileACopyGoesOn() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(50), Duration.ofSeconds(30)));
        var svc = w.open(SERVICE, str("lanes:2"), 2);
        var started = new CountDownLatch(1);
        var spin = CompletableFuture.supplyAsync(() -> svc.invoke("spin", null, null, b -> started.countDown()));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        var out = java.util.Collections.synchronizedList(new ArrayList<Byte>());
        var both = new CountDownLatch(1);   // a cancel, and two pings, written
        w.written = t -> {
            out.add(t);
            synchronized (out) { if (out.contains(Frames.CANCEL) && out.stream().filter(x -> x == Frames.PING).count() >= 2) both.countDown(); }
        };
        var copying = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        w.beforeCopy = p -> { if (p != null) { copying.countDown(); await(go); } };
        var echo = CompletableFuture.supplyAsync(() -> svc.invoke("echo", str("a")));
        assertTrue(copying.await(20, TimeUnit.SECONDS));
        svc.cancel();   // spin's cancel goes now; echo's waits for its copy
        assertEquals("stopped", new Wire.In(spin.get(20, TimeUnit.SECONDS)).string(), "spin was cancelled while echo's copy went on");
        assertTrue(both.await(20, TimeUnit.SECONDS), () -> "written meanwhile: " + out);
        assertFalse(echo.isDone());
        go.countDown();
        echo.get(20, TimeUnit.SECONDS);
    }

    /**
     * A caller whose thread is interrupted still sends its call: the copy into shared memory opens files, which an
     * interrupt would close under it. The interrupt is kept for the caller.
     */
    @Test
    void anInterruptedCallerStillSendsABigCall() throws Exception {
        Worker w = worker(FAST.withSharedMemoryThreshold(1 << 10));
        var svc = w.open(SERVICE, null);
        byte[] big = TestService.pattern(1 << 20);
        var result = new CompletableFuture<byte[]>();
        var stillInterrupted = new java.util.concurrent.atomic.AtomicBoolean();
        Thread t = new Thread(() -> {
            Thread.currentThread().interrupt();
            try { result.complete(svc.invoke("echo", big)); } catch (Throwable e) { result.completeExceptionally(e); }
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        });
        t.start();
        assertArrayEquals(big, result.get(30, TimeUnit.SECONDS));
        t.join(10_000);
        assertTrue(stillInterrupted.get());
    }

    /** An interrupt that comes during the copy, not before: the call is copied again, and the interrupt kept. */
    @Test
    void aCallerInterruptedDuringItsCopyStillSendsABigCall() throws Exception {
        Worker w = worker(FAST.withSharedMemoryThreshold(1 << 10));
        var svc = w.open(SERVICE, null);
        byte[] big = TestService.pattern(1 << 20);
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        w.beforeCopy = p -> { if (p != null && !once.getAndSet(true)) Thread.currentThread().interrupt(); };   // the first slot is mapped after it
        var result = new CompletableFuture<byte[]>();
        var stillInterrupted = new java.util.concurrent.atomic.AtomicBoolean();
        Thread t = new Thread(() -> {
            try { result.complete(svc.invoke("echo", big)); } catch (Throwable e) { result.completeExceptionally(e); }
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        });
        t.start();
        assertArrayEquals(big, result.get(30, TimeUnit.SECONDS));
        t.join(10_000);
        assertTrue(stillInterrupted.get());
    }

    /** A worker that dies while a call is copied (its shared memory going with it) fails the call as a crash. */
    @Test
    void aWorkerThatDiesDuringACopyFailsTheCallAsACrash() throws Exception {
        Worker w = worker(FAST.withSharedMemoryThreshold(1 << 10));
        var svc = w.open(SERVICE, null);
        long pid = pid(svc);
        w.beforeCopy = p -> {
            if (p == null || p.length < 1 << 10) return;
            try {
                assertEquals(0, new ProcessBuilder("kill", "-KILL", Long.toString(pid)).start().waitFor());
                for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20); w.isRunning(); ) {
                    assertTrue(System.nanoTime() < end, "it died");
                    Thread.sleep(10);
                }
            } catch (Exception e) { throw new AssertionError(e); }
        };
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("echo", TestService.pattern(1 << 20)));
        assertEquals(pid, e.pid());
    }

    /** A worker answers pings while it copies a big call in: a slow copy there isn't silence. */
    @Test
    void aSlowCopyInIsNotSilence() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)).withSharedMemoryThreshold(1 << 10)
                .withJvmArgs("-Dfornax.worker.copyInDelayMs=3000"));
        var svc = w.open(SERVICE, null);
        byte[] big = TestService.pattern(1 << 20);
        assertArrayEquals(big, svc.invoke("echo", big));
        assertEquals(1, w.starts(), "it wasn't killed while it copied");
    }

    /** What the worker copies in, it acts on in the order it was sent: a cancel sent while its call is copied in stops it. */
    @Test
    void aCancelFollowsItsCallThoughTheCallsCopyInIsSlow() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)).withSharedMemoryThreshold(1 << 10)
                .withJvmArgs("-Dfornax.worker.copyInDelayMs=2000"));
        var svc = w.open(SERVICE, null);
        var sentCall = new CountDownLatch(1);
        w.written = t -> { if (t == Frames.CALL) sentCall.countDown(); };
        var spin = CompletableFuture.supplyAsync(() -> svc.invoke("spin", TestService.pattern(1 << 20), null, b -> {}));
        assertTrue(sentCall.await(20, TimeUnit.SECONDS));
        svc.cancel();   // written at once, while the worker still copies the call in
        assertEquals("stopped", new Wire.In(spin.get(30, TimeUnit.SECONDS)).string());
        assertEquals(1, w.starts());
    }

    /**
     * A worker that goes deletes the shared folder: a big call being copied into it then fails as the worker's crash,
     * not as one that couldn't be sent.
     */
    @Test
    void aCallWhoseSharedFolderIsGoneFailsAsTheCrash() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)).withSharedMemoryThreshold(1 << 10));
        var svc = w.open(SERVICE, null);
        long pid = pid(svc);
        var shared = w.sharedDir();
        assertNotNull(shared);
        assertEquals(0, new ProcessBuilder("kill", "-STOP", Long.toString(pid)).start().waitFor());   // as it exits, say
        deleteTree(shared);
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("echo", TestService.pattern(1 << 20)));   // a new slot: no folder
        assertTrue(e.getMessage().contains("stopped answering"), e.toString());
    }

    /** A shared folder deleted under a worker that goes on (a temp cleaner, say): a big call fails, rather than wait for good. */
    @Test
    void aCallWhoseSharedFolderIsGoneUnderALiveWorkerFails() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)).withSharedMemoryThreshold(1 << 10));
        var svc = w.open(SERVICE, null);
        var shared = w.sharedDir();
        assertNotNull(shared);
        deleteTree(shared);
        var call = CompletableFuture.supplyAsync(() -> svc.invoke("echo", TestService.pattern(1 << 20)));
        var e = assertThrows(ExecutionException.class, () -> call.get(30, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, e.getCause(), e.toString());
        assertEquals("a", new Wire.In(svc.invoke("echo", str("a"))).string(), "the worker goes on");
    }

    /** The worker dies while a big call is in shared memory, its frame not yet made: the call fails as the crash. */
    @Test
    void aWorkerThatDiesMidCopyFailsTheCallAsTheCrash() throws Exception {
        Worker w = worker(FAST.withSharedMemoryThreshold(1 << 10));
        var svc = w.open(SERVICE, null);
        long pid = pid(svc);
        w.afterShared = () -> {
            w.afterShared = () -> {};
            ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (w.isRunning() && System.nanoTime() < end) pause(10);   // until it is found dead, its slots unmapped
            assertFalse(w.isRunning());
        };
        var e = assertThrows(WorkerCrashedException.class, () -> svc.invoke("echo", TestService.pattern(1 << 20)));
        assertTrue(e.getMessage().contains("crashed") || e.getMessage().contains("closed its connection"), e.toString());
    }

    /** A cancel that comes while its call is still being copied goes after the call, and stops it. */
    @Test
    void aCancelDuringItsCallsCopyStopsTheCall() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var copying = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        w.beforeCopy = p -> { if (copying.getCount() > 0) { copying.countDown(); await(go); } };
        var spin = CompletableFuture.supplyAsync(() -> svc.invoke("spin", null, null, b -> {}));
        assertTrue(copying.await(20, TimeUnit.SECONDS));
        svc.cancel();   // spin is being copied: not queued yet
        go.countDown();
        assertEquals("stopped", new Wire.In(spin.get(20, TimeUnit.SECONDS)).string());
    }

    /** A worker's start isn't silence, however long it takes: the start timeout has that. */
    @Test
    void aSlowStartIsNotSilence() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)));
        w.afterConnect = () -> pause(1500);   // a start longer than the heartbeat's timeout
        var svc = w.open(SERVICE, str("slow-open:500"));   // and nothing heard by the first beat: the load takes longer
        assertEquals("a", new Wire.In(svc.invoke("echo", str("a"))).string());
        assertEquals(1, w.starts(), "it wasn't killed for its start");
    }

    /** A timeout too long to count in nanoseconds is a long one, and the heartbeat goes on. */
    @Test
    void aHugeTimeoutKeepsTheHeartbeat() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(50), Duration.ofSeconds(Long.MAX_VALUE)));
        var pings = new CountDownLatch(3);
        w.written = t -> { if (t == Frames.PING) pings.countDown(); };
        var svc = w.open(SERVICE, null);
        assertTrue(pings.await(20, TimeUnit.SECONDS), "pings go on: " + pings.getCount() + " short of three");
        assertEquals("a", new Wire.In(svc.invoke("echo", str("a"))).string());
    }

    /** A heartbeat too long to count in milliseconds, with a timeout longer still, is a long one: the worker starts. */
    @Test
    void aHugeHeartbeatStarts() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofSeconds(Long.MAX_VALUE - 1), Duration.ofSeconds(Long.MAX_VALUE)));
        var svc = w.open(SERVICE, null);
        assertEquals("a", new Wire.In(svc.invoke("echo", str("a"))).string());
    }

    @Test
    void aHeartbeatMustBeShorterThanItsTimeout() {
        for (var d : List.of(List.of(Duration.ofSeconds(5), Duration.ofSeconds(5)), List.of(Duration.ofSeconds(10), Duration.ofSeconds(5)),
                List.of(Duration.ZERO, Duration.ofSeconds(5)), List.of(Duration.ofMillis(-1), Duration.ofSeconds(5)),
                List.of(Duration.ofMillis(10), Duration.ofSeconds(-5))))
            assertThrows(IllegalArgumentException.class, () -> FAST.withHeartbeat(d.get(0), d.get(1)), d.toString());
        FAST.withHeartbeat(Duration.ofMillis(1), Duration.ofMillis(2));
    }

    /** A copy doesn't hide a worker that has stopped: it is killed while the copy goes on. */
    @Test
    void aStoppedWorkerIsKilledWhileACopyGoesOn() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)));
        var svc = w.open(SERVICE, null);
        long pid = pid(svc);
        var copying = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        w.beforeCopy = p -> { if (p != null) { copying.countDown(); await(go); } };
        var echo = CompletableFuture.supplyAsync(() -> svc.invoke("echo", str("a")));
        assertTrue(copying.await(20, TimeUnit.SECONDS));
        assertEquals(0, new ProcessBuilder("kill", "-STOP", Long.toString(pid)).start().waitFor());
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
            assertTrue(System.nanoTime() < end, "killed while the copy goes on");
            Thread.sleep(50);
        }
        go.countDown();
        var e = assertThrows(ExecutionException.class, () -> echo.get(30, TimeUnit.SECONDS));
        assertTrue(e.getCause().getMessage().contains("stopped answering"), e.toString());
    }

    private static void await(CountDownLatch l) {
        try { assertTrue(l.await(30, TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new AssertionError(e); }
    }

    /** More than the socket holds, so that nothing more is written, pings included: the wait for it to be read counts. */
    @Test
    void aWorkerThatStopsReadingIsKilled() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofMillis(100), Duration.ofSeconds(1)).withSharedMemoryThreshold(16 << 20));
        var svc = w.open(SERVICE, str("lanes:2"), 2);
        long pid = pid(svc);
        assertEquals(0, new ProcessBuilder("kill", "-STOP", Long.toString(pid)).start().waitFor());
        var call = CompletableFuture.supplyAsync(() -> svc.invoke("echo", TestService.pattern(8 << 20)));   // the writer blocks on it
        var e = assertThrows(ExecutionException.class, () -> call.get(30, TimeUnit.SECONDS));
        assertTrue(e.getCause().getMessage().contains("stopped answering"), e.toString());
    }

    /** The call runs on in the worker: one that can't be told to stop isn't one that failed. */
    @Test
    void aCancelThatCantBeSentLeavesTheCallRunning() throws Exception {
        Worker w = worker(FAST.withHeartbeat(Duration.ofSeconds(20), Duration.ofSeconds(60)));
        var svc = w.open(SERVICE, null);
        var started = new CountDownLatch(1);
        var spin = CompletableFuture.supplyAsync(() -> svc.invoke("spin", null, null, b -> started.countDown()));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        var failed = new CountDownLatch(1);
        var said = java.util.Collections.synchronizedList(new ArrayList<String>());
        var log = java.util.logging.Logger.getLogger(Worker.class.getName());
        var h = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord r) {
                said.add(r.getLevel() + " " + r.getMessage());
                throw new OutOfMemoryError("for the test, as it is logged");   // the writer goes on all the same
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        log.addHandler(h);
        try {
            w.beforeCopy = p -> { w.beforeCopy = q -> {}; failed.countDown(); throw new OutOfMemoryError("for the test"); };
            svc.cancel();
            assertTrue(failed.await(20, TimeUnit.SECONDS));
            svc.cancel();   // behind the first: that has been dealt with when this is
            assertEquals("stopped", new Wire.In(spin.get(20, TimeUnit.SECONDS)).string());
        } finally {
            log.removeHandler(h);
        }
        assertTrue(said.stream().anyMatch(m -> m.startsWith("WARNING ") && m.contains("cancel") && m.contains("OutOfMemoryError")), said::toString);
    }

    private static void pause(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { throw new AssertionError(e); }
    }

    @Test
    void closeEndsTheWorkerAndFailsTheCallInFlight() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        long pid = w.pid();
        var started = new CompletableFuture<Void>();
        var failure = new AtomicReference<Throwable>();
        Thread t = Thread.ofVirtual().start(() -> {
            try { svc.invoke("spin", null, null, b -> started.complete(null)); } catch (Throwable e) { failure.set(e); }
        });
        started.get(30, TimeUnit.SECONDS);
        w.close();
        t.join(30_000);
        assertInstanceOf(IllegalStateException.class, failure.get());
        assertFalse(failure.get() instanceof WorkerCrashedException);
        ProcessHandle.of(pid).ifPresent(h -> h.onExit().orTimeout(10, TimeUnit.SECONDS).join());
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the worker is gone");
        assertThrows(IllegalStateException.class, () -> svc.invoke("echo", null));
        w.close();  // idempotent
    }

    @Test
    void closingAnInstanceFreesItAndKeepsTheWorker() {
        Worker w = worker(FAST);
        var a = w.open(SERVICE, null);
        var b = w.open(SERVICE, null);
        long pid = w.pid();
        a.close();
        a.close();
        assertThrows(IllegalStateException.class, () -> a.invoke("echo", null));
        assertEquals("b", new Wire.In(b.invoke("echo", str("b"))).string());
        assertEquals(pid, w.pid());
    }

    @Test
    void theWorkerDiesWithItsParent() throws Exception {
        var r = ForkedJvm.run(ForkedMains.WorkerParent.class, List.of());
        long pid = ForkedJvm.value(r.output(), "worker");
        var handle = ProcessHandle.of(pid);
        if (handle.isPresent()) handle.get().onExit().get(15, TimeUnit.SECONDS);
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "worker " + pid + " outlived its parent");
    }

    @Test
    void isolationIsASetting() {
        assertEquals(Isolation.IN_PROCESS, Isolation.parse(null));
        assertEquals(Isolation.IN_PROCESS, Isolation.parse("inprocess"));
        assertEquals(Isolation.IN_PROCESS, Isolation.parse("in-process"));
        assertEquals(Isolation.PROCESS, Isolation.parse("PROCESS"));
        assertThrows(IllegalArgumentException.class, () -> Isolation.parse("thread"));
    }

    /** A name nobody can have put a link at beforehand: the temporary directory is everyone's. */
    @Test void aWorkersErrorFileHasANameThatCantBeGuessed() {
        var a = Worker.errorFile();
        assertNotEquals(a, Worker.errorFile());
        assertTrue(a.getFileName().toString().matches("fornax-worker-[0-9a-f-]{36}-hs_err_pid%p\\.log"), a.toString());
    }

    // ---- an interrupted caller is its own business: never another call's ----

    /** Runs body on a thread that is interrupted before it starts. What it throws, if anything. */
    static Throwable interrupted(Runnable body) throws InterruptedException {
        var thrown = new AtomicReference<Throwable>();
        var flag = new java.util.concurrent.atomic.AtomicBoolean();
        Thread t = new Thread(() -> {
            Thread.currentThread().interrupt();
            try { body.run(); } catch (Throwable e) { thrown.set(e); }
            flag.set(Thread.currentThread().isInterrupted());
        });
        t.start();
        t.join(45_000);
        assertFalse(t.isAlive(), "still at it");
        assertTrue(flag.get(), "its interrupt is kept for it to see");
        return thrown.get();
    }

    /** The worker with a call of one model running in it, while what follows happens to it. */
    private void whileAnotherRuns(java.util.function.BiConsumer<Worker, Worker.Instance> what) throws Exception {
        Worker w = worker(FAST);
        var other = w.open(SERVICE, null);
        var mine = w.open(SERVICE, null);
        long pid = w.pid();
        var started = new CountDownLatch(1);
        var spin = CompletableFuture.supplyAsync(() -> other.invoke("spin", null, null, b -> started.countDown()));
        assertTrue(started.await(20, TimeUnit.SECONDS));
        what.accept(w, mine);
        assertFalse(spin.isDone(), () -> "the other model's call: " + spin);
        assertEquals(pid, w.pid());
        other.cancel();
        assertEquals("stopped", new Wire.In(spin.get(20, TimeUnit.SECONDS)).string());
        assertEquals(1, w.starts());
    }

    @Test void anInterruptedCallersCallLeavesTheWorkerAlone() throws Exception {
        whileAnotherRuns((w, mine) -> {
            try { assertNull(interrupted(() -> assertEquals("a", new Wire.In(mine.invoke("echo", str("a"))).string()))); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        });
    }

    @Test void anInterruptedCallersBigCallLeavesTheWorkerAlone() throws Exception {
        byte[] big = TestService.pattern(3 << 20);
        whileAnotherRuns((w, mine) -> {
            try { assertNull(interrupted(() -> assertArrayEquals(big, mine.invoke("echo", big)))); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        });
    }

    @Test void anInterruptedCloseOfAModelLeavesTheWorkerAlone() throws Exception {
        whileAnotherRuns((w, mine) -> {
            try { assertNull(interrupted(mine::close)); } catch (InterruptedException e) { throw new AssertionError(e); }
        });
    }

    @Test void anInterruptedPingLoadOrCancelLeavesTheWorkerAlone() throws Exception {
        whileAnotherRuns((w, mine) -> {
            try {
                assertNull(interrupted(w::ping));
                assertNull(interrupted(() -> w.open(SERVICE, null).invoke("echo", str("a"))));
                assertNull(interrupted(mine::cancel));
            } catch (InterruptedException e) { throw new AssertionError(e); }
        });
    }

    @Test void interruptsThatKeepComingLeaveTheWorkerAlone() throws Exception {
        byte[] big = TestService.pattern(60 << 10);   // through the socket: a write long enough to land in
        whileAnotherRuns((w, mine) -> {
            var end = new java.util.concurrent.atomic.AtomicBoolean();
            var thrown = new AtomicReference<Throwable>();
            Thread t = new Thread(() -> {
                try { for (int i = 0; i < 2000; i++) mine.invoke("echo", big); } catch (Throwable e) { thrown.set(e); }
            });
            t.start();
            while (t.isAlive() && !end.get()) { t.interrupt(); Thread.yield(); }
            assertNull(thrown.get());
        });
    }

    @Test void anInterruptedCallerStartsAWorker() throws Exception {
        Worker w = worker(FAST);
        assertNull(interrupted(() -> assertEquals("a", new Wire.In(w.open(SERVICE, null).invoke("echo", str("a"))).string())));
        assertEquals(1, w.starts());
    }

    @Test void anInterruptedCloseOfTheWorkerEndsIt() throws Exception {
        Worker w = worker(FAST);
        long pid = pid(w.open(SERVICE, null));
        assertNull(interrupted(w::close));
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "it has gone when close returns");
    }

    // ---- what a worker is given, and leaves ----

    @Test void aWorkerIsGivenNoneOfTheAppsOwnEnvironment() {
        assertNotNull(System.getenv("FORNAX_TEST_SECRET"), "build.gradle sets it, to be kept from the worker");
        var names = new Wire.In(worker(FAST).open(SERVICE, null).invoke("env", null)).string().split("\n");
        for (String n : names) assertTrue(WorkerEnvironment.passes(n), n);
        assertTrue(List.of(names).contains("PATH"));
        assertTrue(List.of(names).contains("HOME") || List.of(names).contains("USERPROFILE"));
    }

    /**
     * A shared server's workers (#1261) are given its model cache as HF_HOME and its model folders as FORNAX_MODEL_DIRS,
     * and none of the cache, Hub or folder variables of the environment it was started with, as a detached one's are:
     * through the options its runtime starts them with ({@link Worker.Options#environmentEdit}), never a setting of the
     * JVM's (#1273). The edit comes before the worker's own variables, is kept by the options' other withs, and is
     * given again to a worker that restarts after a crash; a worker with none is given the environment as it is.
     */
    @Test void aWorkerIsGivenItsOptionsEnvironmentEdit() throws Exception {
        var l = new org.fornax4j.api.SharedLocations(java.nio.file.Path.of("/srv/data"), "f",
                java.nio.file.Path.of("/srv/models"), "f", List.of(java.nio.file.Path.of("/srv/comfy")), "f");
        var env = new java.util.HashMap<>(java.util.Map.of("HF_HOME", "/app/hf", "HF_HUB_CACHE", "/app/hub",
                "HF_ENDPOINT", "https://mirror.example", "HF_HUB_OFFLINE", "1", "FORNAX_MODEL_DIRS", "/app/comfy",
                "PATH", "/usr/bin"));
        l.cacheEnvironment(env);
        assertEquals(java.util.Map.of("HF_HOME", "/srv/models", "FORNAX_MODEL_DIRS", "/srv/comfy", "PATH", "/usr/bin"),
                env);

        var edited = FAST.withEnvironmentEdit(l::cacheEnvironment).withEchoOutput(false)
                .withEnvironment(java.util.Map.of("MY_SETTING", "mine"));
        assertTrue(edited.toString().endsWith(", environmentEdit]"), edited.toString());
        var svc = worker(edited).open(SERVICE, null);
        assertEquals("/srv/models", new Wire.In(svc.invoke("var", str("HF_HOME"))).string());
        assertEquals("/srv/comfy", new Wire.In(svc.invoke("var", str("FORNAX_MODEL_DIRS"))).string());
        assertEquals("mine", new Wire.In(svc.invoke("var", str("MY_SETTING"))).string());
        var names = List.of(new Wire.In(svc.invoke("env", null)).string().split("\n"));
        for (String n : List.of("HF_HUB_CACHE", "HF_ENDPOINT", "HF_HUB_OFFLINE", "HF_TOKEN"))
            assertFalse(names.contains(n), n + " " + names);
        assertThrows(WorkerCrashedException.class, () -> svc.invoke("exit", null));
        assertEquals("/srv/models", new Wire.In(svc.invoke("var", str("HF_HOME"))).string(), "restarted: the same");

        // the worker's own variables after the edit: a model's settings win over a runtime's
        var own = worker(FAST.withEnvironmentEdit(e -> e.put("MY_SETTING", "the runtime's"))
                .withEnvironment(java.util.Map.of("MY_SETTING", "the engine's"))).open(SERVICE, null);
        assertEquals("the engine's", new Wire.In(own.invoke("var", str("MY_SETTING"))).string());

        var none = worker(FAST).open(SERVICE, null);
        assertEquals(String.valueOf(System.getenv("HF_HOME")), String.valueOf(new Wire.In(none.invoke("var",
                str("HF_HOME"))).string()), "no edit: the environment's");
    }

    /**
     * Two runtimes in one JVM give the workers their loads start each its own environment (#1273): what their
     * providers hand their engines ({@code InProcessProvider.workerOptions}) carries the runtime's edit, so an app's
     * own server beside the shared one, and a runtime with none, give theirs none of the other's.
     */
    @Test void twoRuntimesGiveTheirWorkersTheirOwnEnvironment() throws Exception {
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(java.nio.file.Path.of("/nowhere"))
                .modelFolders(org.fornax4j.hub.ModelFolders.none()).offline(true).build();
        try (var shared = new LocalRuntime(LocalRuntime.Settings.defaults(hub));
             var app = new LocalRuntime(LocalRuntime.Settings.defaults(hub));
             var plain = new LocalRuntime(LocalRuntime.Settings.defaults(hub))) {
            shared.workerEnvironment(e -> e.put("HF_HOME", "/srv/models"));
            app.workerEnvironment(e -> e.put("HF_HOME", "/app/models"));
            assertNull(plain.workerOptions().environmentEdit(), "none set: none");
            List<String> seen = new ArrayList<>();
            for (var r : List.of(shared, app, plain))
                seen.add(String.valueOf(new Wire.In(worker(r.workerOptions().withBackoff(Duration.ofMillis(50),
                        Duration.ofSeconds(1))).open(SERVICE, null).invoke("var", str("HF_HOME"))).string()));
            assertEquals(List.of("/srv/models", "/app/models", String.valueOf(System.getenv("HF_HOME"))), seen);
        }
    }

    @Test void aWorkerIsGivenWhatTheAppPassesIt() {
        var o = FAST.withEnvironment(java.util.Map.of("MY_SETTING", "mine", "TZ", "Antarctica/Troll"));
        var svc = worker(o.withEchoOutput(false).withJvmArgs().withClassPath(null).withSharedMemoryThreshold(1 << 10)
                .withHeartbeat(Duration.ofSeconds(2), Duration.ofSeconds(30)).withBackoff(Duration.ofMillis(50), Duration.ofSeconds(1))).open(SERVICE, null);
        assertEquals("mine", new Wire.In(svc.invoke("var", str("MY_SETTING"))).string());
        assertEquals("Antarctica/Troll", new Wire.In(svc.invoke("var", str("TZ"))).string(), "in place of this JVM's");
        assertFalse(o.toString().contains("mine"), o.toString());
        assertTrue(o.toString().contains("MY_SETTING"), o.toString());
    }

    @Test void theEnvironmentPassedIsAListOfWhatPasses() {
        for (String n : List.of("PATH", "HOME", "LC_ALL", "LD_LIBRARY_PATH", "XDG_CACHE_HOME", "XDG_RUNTIME_DIR", "VK_ICD_FILENAMES", "VK_DRIVER_FILES",
                "GGML_VK_VISIBLE_DEVICES", "GGML_VK_MAX_NODES_PER_SUBMIT", "GGML_VK_SUBMIT_BUDGET_MS", "GGML_CUDA_DISABLE_GRAPHS", "HSA_OVERRIDE_GFX_VERSION", "HIP_VISIBLE_DEVICES",
                "CUDA_VISIBLE_DEVICES", "MESA_VK_DEVICE_SELECT", "RADV_DEBUG", "DRI_PRIME", "FORNAX_VERBOSE", "FORNAX_LIBRARY_PATH", "HF_HUB_CACHE",
                "ASAN_OPTIONS", "MALLOC_ARENA_MAX", "NODEVICE_SELECT", "DISABLE_LAYER_AMD_SWITCHABLE_GRAPHICS_1", "ENABLE_LAYER_MESA_X", "ROCBLAS_LAYER", "TENSILE_DB", "LIBGL_DEBUG", "GALLIUM_HUD", "ACO_DEBUG", "AMDVLK_ENABLE_DEVELOPING_EXT"))
            assertTrue(WorkerEnvironment.passes(n, false), n);
        for (String n : List.of("HF_TOKEN", "HUGGING_FACE_HUB_TOKEN", "HF_TOKEN_PATH", "FORNAX_API_KEY", "FORNAX_STUDIO_SECRET", "AWS_SECRET_ACCESS_KEY",
                "GITHUB_TOKEN", "DATABASE_URL", "PGPASSWORD", "NVIDIA_API_KEY", "LLAMA_API_KEY", "LLAMA_ARG_HF_TOKEN", "AMD_PASSWORD", "INTEL_CREDENTIALS",
                "http_proxy", "SSH_AUTH_SOCK", "JAVA_TOOL_OPTIONS", "FORNAX_ANYTHING_ELSE", "FORNAX_ISOLATION", "FORNAX_CORE_DUMPS", "HF_ANYTHING_ELSE", "GGML_my_token", "path", "NGC_CLI"))
            assertFalse(WorkerEnvironment.passes(n, false), n);
        assertTrue(WorkerEnvironment.passes("SystemRoot", true));
        assertTrue(WorkerEnvironment.passes("Path", true));
        assertFalse(WorkerEnvironment.passes("llama_api_key", true));
    }

    @Test void macOSsTextEncodingPassesOnMacOSAndNothingLikeIt() {
        assertTrue(WorkerEnvironment.passes("__CF_USER_TEXT_ENCODING", false, true));
        assertFalse(WorkerEnvironment.passes("__CF_USER_TEXT_ENCODING", false, false));
        assertFalse(WorkerEnvironment.passes("__CF_USER_TEXT_ENCODING", true, false));
        for (String n : List.of("__CF_USER_TEXT_ENCODING_X", "__cf_user_text_encoding", "__CF_OTHER", "__CFPREFERENCES_AVOID_DAEMON", "Apple_PubSub_Socket_Render",
                "APPLE_ID_PASSWORD", "SECURITYSESSIONID", "__CFBundleIdentifier", "XPC_SERVICE_NAME"))
            assertFalse(WorkerEnvironment.passes(n, false, true), n);
    }

    /** A limit of 1 and not 0: see CoreDumps. */
    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void aWorkerTurnsItsCoreDumpsOff() throws Exception {
        String limits = new Wire.In(worker(FAST).open(SERVICE, null).invoke("limits", null)).string();
        String core = limits.lines().filter(l -> l.startsWith("Max core file size")).findFirst().orElseThrow();
        String here = Files.readString(java.nio.file.Path.of("/proc/self/limits"));
        String most = here.lines().filter(l -> l.startsWith("Max core file size")).findFirst().orElseThrow().trim().split(" +")[5];
        String set = most.equals("0") ? "0" : "1";   // a hard limit of 0 can't be raised
        assertTrue(core.matches("Max core file size +" + set + " +" + set + " .*"), core);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void aPayloadThatCantBeSentFailsItsCallAndNoMore() throws Exception {
        Worker w = worker(FAST);
        var svc = w.open(SERVICE, null);
        var was = Files.getPosixFilePermissions(w.sharedDir());
        Files.setPosixFilePermissions(w.sharedDir(), java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
        org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(w.sharedDir()), "root");
        var e = assertThrows(IllegalStateException.class, () -> svc.invoke("echo", new byte[3 << 20]));
        assertTrue(e.getMessage().contains("could not send"), e.getMessage());
        assertEquals("a", new Wire.In(svc.invoke("echo", str("a"))).string());
        Files.setPosixFilePermissions(w.sharedDir(), was);
        assertEquals(3 << 20, svc.invoke("echo", new byte[3 << 20]).length);
        assertEquals(1, w.starts());
    }

    @Test void jvmOptionsFromTheEnvironmentAreSaidNotToPass() {
        var none = java.util.Set.<String>of();
        assertNull(WorkerEnvironment.message(java.util.Set.of("PATH", "HF_TOKEN"), none));
        String m = WorkerEnvironment.message(java.util.Set.of("PATH", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS"), none);
        assertTrue(m.startsWith("JAVA_TOOL_OPTIONS and JDK_JAVA_OPTIONS are set"), m);
        assertNull(WorkerEnvironment.message(java.util.Set.of("JAVA_TOOL_OPTIONS"), java.util.Set.of("JAVA_TOOL_OPTIONS")), "passed after all");
    }

    @Test void aClosedWorkersThreadsEnd() throws Exception {
        Worker w = new Worker("threads", FAST);
        pid(w.open(SERVICE, null));
        java.util.function.Supplier<List<String>> threads = () -> Thread.getAllStackTraces().keySet().stream().map(Thread::getName)
                .filter(n -> n.startsWith("fornax-worker-") && n.endsWith("-threads")).toList();
        assertEquals(3, threads.get().size(), () -> "its output, its reader and its writer: " + threads.get());
        w.close();
        for (int i = 0; i < 100 && !threads.get().isEmpty(); i++) Thread.sleep(50);
        assertEquals(List.of(), threads.get());
    }

    @Test void aWorkerThatCantStartSaysWhoStartedIt() {
        Worker w = worker(FAST.withJvmArgs("-XX:NoSuchOption"));
        var e = assertThrows(WorkerCrashedException.class, () -> w.open(SERVICE, null));
        assertTrue(java.util.Arrays.stream(e.getSuppressed()).flatMap(t -> java.util.Arrays.stream(t.getStackTrace()))
                .anyMatch(f -> f.getMethodName().contains("aWorkerThatCantStartSaysWhoStartedIt")), () -> java.util.Arrays.toString(e.getSuppressed()));
    }

    @Test void anEnvironmentThatCantBeIsRefusedWhereItIsMade() {
        for (String n : List.of("", "A=B", "=A", "A\0B"))
            assertThrows(IllegalArgumentException.class, () -> FAST.withEnvironment(java.util.Map.of(n, "v")), n);
        var e = assertThrows(IllegalArgumentException.class, () -> FAST.withEnvironment(java.util.Map.of("A", "sec\0ret")));
        assertFalse(e.getMessage().contains("sec"), e.getMessage());
        FAST.withEnvironment(java.util.Map.of("A", "", "B", "x=y"));
    }

    @Test void aStartThatFailsForAnyReasonLeavesNothing() throws Exception {
        // its own folders, as they are made: never by listing the temp folders, which other JVMs make and remove too (#386)
        java.util.Set<java.nio.file.Path> made = java.util.concurrent.ConcurrentHashMap.newKeySet();
        Worker w = worker(FAST.withJvmArgs("no\0argument"));   // ProcessBuilder's IOException
        w.madeFolder = made::add;
        assertThrows(RuntimeException.class, () -> w.open(SERVICE, null));
        Worker v = worker(FAST);
        v.madeFolder = made::add;
        v.afterConnect = () -> { throw new ArithmeticException("test"); };   // after it connected
        assertThrows(ArithmeticException.class, () -> v.open(SERVICE, null));
        assertFalse(v.isRunning());
        assertFalse(made.isEmpty());
        assertEquals(List.of(), made.stream().filter(Files::exists).toList());
        for (int i = 0; i < 100 && ProcessHandle.current().children().anyMatch(ProcessHandle::isAlive); i++) Thread.sleep(50);
        assertEquals(0, ProcessHandle.current().children().filter(ProcessHandle::isAlive).count(), "nor the process");
    }

    @Test void aLauncherStartsTheWorkerInItsPlaceWithWhatItWouldHaveHad() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isExecutable(java.nio.file.Path.of("/usr/bin/env")), "no /usr/bin/env here");
        List<java.nio.file.Path> given = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean bound = new java.util.concurrent.atomic.AtomicBoolean();
        Worker w = new Worker("test", FAST, (socket, shared) -> {
            bound.set(Files.exists(socket));
            given.add(socket);
            given.add(shared);
            return List.of("/usr/bin/env");   // runs the java command it is given, in its own place (execvp)
        });
        workers.add(w);
        var svc = w.open(SERVICE, null);
        assertEquals(w.pid(), pid(svc), "the launcher's process is the worker's");
        assertEquals(2, given.size());
        assertTrue(bound.get(), "the socket, bound before the launcher is asked");
        java.nio.file.Path shared = given.get(1);
        assertEquals(shared, w.sharedDir());
        if (shared.getFileSystem().supportedFileAttributeViews().contains("posix"))
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(shared)));
        var names = List.of(new Wire.In(svc.invoke("env", null)).string().split("\n"));
        for (String n : names) assertTrue(WorkerEnvironment.passes(n), "the environment is trimmed as ever: " + n);
        w.close();
        assertFalse(Files.exists(shared), "its shared folder is deleted as it ends");
    }

    /** A launcher that passes the worker its channel (#894): the worker connects nothing, and works as one that does. */
    @Test @org.junit.jupiter.api.condition.EnabledOnOs({org.junit.jupiter.api.condition.OS.LINUX, org.junit.jupiter.api.condition.OS.MAC})
    void aLauncherThatPassesTheChannelHasTheWorkerConnectNothing() {
        Worker w = new Worker("test", FAST, new ChannelPassingLauncher(false));
        workers.add(w);
        var svc = w.open(SERVICE, null);
        assertEquals(w.pid(), pid(svc), "the launcher's process is the worker's");
        String in = new Wire.In(svc.invoke("inherited", null)).string();
        assertTrue(in.contains("SocketChannel") && in.contains("connected"), "its standard input is its channel: " + in);
        assertEquals("hi", new Wire.In(svc.invoke("echo", str("hi"))).string());
        byte[] big = svc.invoke("big", num(1 << 20));   // through shared memory, as ever
        assertEquals(1 << 20, big.length);
        assertTrue(w.ping().toMillis() < 10_000);
        java.nio.file.Path shared = w.sharedDir();
        long pid = w.pid();
        w.close();
        ProcessHandle.of(pid).ifPresent(h -> h.onExit().orTimeout(10, TimeUnit.SECONDS).join());
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "it goes when it is closed");
        assertFalse(Files.exists(shared), "its shared folder is deleted as it ends");
    }

    /** Connected before its JVM starts, a worker that never starts is timed by the start timeout, and fails as one that didn't start. */
    @Test @org.junit.jupiter.api.condition.EnabledOnOs({org.junit.jupiter.api.condition.OS.LINUX, org.junit.jupiter.api.condition.OS.MAC})
    void aPassedChannelsWorkerThatNeverStartsTimesOut() {
        var o = new Worker.Options(List.of(), null, Duration.ofMillis(200), Duration.ofMillis(1000), Duration.ofSeconds(4), FAST.sharedMemoryThreshold(),
                FAST.backoff(), FAST.maxBackoff(), true);
        Worker w = new Worker("test", o, new ChannelPassingLauncher(true));
        workers.add(w);
        long start = System.nanoTime();
        WorkerCrashedException e = assertThrows(WorkerCrashedException.class, () -> w.open(SERVICE, null));
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue(e.getMessage().contains("did not start within PT4S"), e.getMessage());
        assertTrue(ms >= 3500 && ms < 30_000, "by its start timeout, not the heartbeat's: " + ms + " ms");
    }

    @Test @org.junit.jupiter.api.condition.EnabledOnOs({org.junit.jupiter.api.condition.OS.LINUX, org.junit.jupiter.api.condition.OS.MAC})
    void aWorkerPassedItsChannelDiesWithItsParent() throws Exception {
        var r = ForkedJvm.run(ForkedMains.WorkerParent.class, List.of(), "passed");
        long pid = ForkedJvm.value(r.output(), "worker");
        var handle = ProcessHandle.of(pid);
        if (handle.isPresent()) handle.get().onExit().get(15, TimeUnit.SECONDS);
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "worker " + pid + " outlived its parent");
    }

    @Test void aLauncherThatRefusesFailsTheStartAndLeavesNothing() {
        java.util.Set<java.nio.file.Path> made = java.util.concurrent.ConcurrentHashMap.newKeySet();
        Worker w = new Worker("test", FAST, (socket, shared) -> { throw new IllegalStateException("not this folder"); });
        workers.add(w);
        w.madeFolder = made::add;
        assertEquals("not this folder", assertThrows(IllegalStateException.class, () -> w.open(SERVICE, null)).getMessage());
        assertFalse(w.isRunning());
        assertFalse(made.isEmpty());
        assertEquals(List.of(), made.stream().filter(Files::exists).toList());
    }

    /**
     * Deletes this worker's own shared folder, found through {@link Worker#sharedDir}. Never by listing the temp folders:
     * other test JVMs on the machine make and remove worker folders there too, and deleting one of theirs breaks their
     * worker, its socket included (#386).
     */
    private static void deleteTree(java.nio.file.Path dir) throws java.io.IOException {
        try (var s = Files.walk(dir)) { for (var p : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
    }

    @Test void aModelThatCantBeFreedEndsItsWorker() throws Exception {
        Worker w = worker(FAST);
        var other = w.open(SERVICE, null);
        long first = pid(other);
        var svc = w.open(SERVICE, str("failingClose"));
        svc.invoke("echo", new byte[] {1});
        svc.close();
        assertFalse(w.isRunning(), "it keeps the model's memory until it ends");
        assertNotEquals(first, pid(other), "the other is loaded anew");
    }

    @Test void aModelThatCantBeFreedLetsAnothersCallFinish() throws Exception {
        Worker w = worker(FAST);
        var other = w.open(SERVICE, null);
        var svc = w.open(SERVICE, str("failingClose"));
        var old = ProcessHandle.of(pid(svc)).orElseThrow();
        var started = new java.util.concurrent.CountDownLatch(1);
        var spin = java.util.concurrent.CompletableFuture.supplyAsync(() -> other.invoke("spin", null, null, e -> started.countDown()));
        assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS));
        svc.close();
        assertTrue(old.isAlive(), "another model's call is running in it");
        assertFalse(w.isRunning(), "retired: nothing new goes to it");
        other.cancel();
        assertEquals("stopped", new Wire.In(spin.get(10, java.util.concurrent.TimeUnit.SECONDS)).string());
        old.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
    }
}
