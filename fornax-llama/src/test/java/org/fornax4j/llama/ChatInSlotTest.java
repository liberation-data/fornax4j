package org.fornax4j.llama;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.fornax4j.ModelThread;
import org.fornax4j.internal.Stopper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A chat on a model with slots, as the server runs it through the provider ({@link LlamaProvider#chatInSlot}), against
 * a ModelThread with lanes standing in for the model: an engine that streams numbered pieces and, stopped, ends with
 * what it has, as the batched llama.cpp shim does. No model is loaded.
 */
@Timeout(20)
class ChatInSlotTest {
    final ModelThread thread = new ModelThread("fake", 2, () -> {});

    @AfterEach void close() { thread.close(); }

    /**
     * Streams up to n pieces ("0", "1", ...), a millisecond apart as a model's tokens are, then answers "all"; stopped,
     * answers how many it had sent. (Flat out, it could fill the stream's buffer before a stop got through, on a slow
     * machine, and overflow instead.)
     */
    String chat(int n, java.util.function.Consumer<String> onContent, Stopper stop) {
        return LlamaProvider.chatInSlot(sub -> thread.<String, String>submit((c, sink) -> {
            for (int i = 0; i < n; i++) {
                if (c.stopRequested()) return "stopped after " + i;
                sink.accept(String.valueOf(i));
                try { Thread.sleep(1); } catch (InterruptedException e) { return "interrupted after " + i; }
            }
            return "all";
        }, sub), onContent, stop);
    }

    @Test void everyPieceIsDeliveredBeforeTheReplyIsReturned() {
        // the SSE stream writes its last chunk once chat returns: content still in the buffer then would be lost
        List<String> got = Collections.synchronizedList(new ArrayList<>());
        String r = chat(40, p -> {
            try { Thread.sleep(5); } catch (InterruptedException e) { throw new RuntimeException(e); }
            got.add(p);
        }, new Stopper());
        assertEquals("all", r);
        assertEquals(40, got.size(), "pieces delivered by the time it returned");
        assertEquals("39", got.getLast());
    }

    @Test void aStopFromTheContentConsumerEndsWithTheTextSoFarAsTheSerialPathDoes() {
        // a stop sequence: FornaxServer stops from onContent and then wants the engine's reply, not a CancellationException
        Stopper stop = new Stopper();
        List<String> got = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean afterStop = new AtomicBoolean();
        String r = chat(100_000, p -> {
            if (stop.requested()) afterStop.set(true);
            got.add(p);
            if (p.equals("3")) stop.stop();
        }, stop);
        assertTrue(r.startsWith("stopped after"), r);
        assertFalse(afterStop.get(), "no piece after the stop: " + got);
    }

    @Test void aStopBeforeTheChatStartsEndsItAtOnce() {
        Stopper stop = new Stopper();
        stop.stop();   // the client went before the model was attached
        List<String> got = Collections.synchronizedList(new ArrayList<>());
        String r = chat(100_000, got::add, stop);
        assertTrue(r.startsWith("stopped after"), r);
        assertTrue(got.isEmpty(), got.toString());
    }

    @Test void aConsumerThatThrowsBecauseTheClientHasGoneFailsTheChatWithThat() {
        // Sse.data throws a CancellationException for a client that has gone: FornaxServer answers 499
        assertThrows(CancellationException.class, () -> chat(100_000, p -> { throw new CancellationException("the client has gone"); },
                new Stopper()));
    }

    /** As the serial chat throws it: with its code, which the server reads for context_length_exceeded. */
    @Test void theEnginesRefusalIsThrownAsItIs() {
        var refusal = new IllegalStateException("llama chat failed (rc=2): the prompt is 9000 tokens, more than the context");
        assertSame(refusal, assertThrows(IllegalStateException.class, () -> LlamaProvider.chatInSlot(
                sub -> thread.<String, String>submit((c, sink) -> { throw refusal; }, sub), null, new Stopper())));
    }

    /**
     * Two requests on the model's two slots at once: stopping one (its client has gone) ends it with its text so far,
     * and the other runs on to its end. cancel() would have stopped both.
     */
    @Test void aStopEndsOnlyItsOwnSlotsRequest() throws Exception {
        Stopper first = new Stopper(), second = new Stopper();
        CountDownLatch bothStarted = new CountDownLatch(2);
        var a = CompletableFuture.supplyAsync(() -> chat(100_000, p -> { if (p.equals("0")) bothStarted.countDown(); }, first));
        var b = CompletableFuture.supplyAsync(() -> chat(300, p -> { if (p.equals("0")) bothStarted.countDown(); }, second));
        assertTrue(bothStarted.await(10, TimeUnit.SECONDS), "both slots generating");
        first.stop();
        assertTrue(a.get(10, TimeUnit.SECONDS).startsWith("stopped after"));
        assertEquals("all", b.get(10, TimeUnit.SECONDS), "the other request ran on");
    }
}
