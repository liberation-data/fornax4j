package org.fornax4j.api;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.fornax4j.api.Priority.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link Priority}: the order of the classes, a class asked for on a thread for a while ({@link Priority#where}) and
 * only ever lowering a call's own, its names on the wire, and a {@link RemoteServer} sending it.
 */
class PriorityTest {

    @Test
    void theClassesGoFromMostUrgentToLeast() {
        assertEquals(List.of(LIVE, INTERACTIVE, BATCH, BACKGROUND), List.of(values()));
        assertEquals(BACKGROUND, lower(BATCH, BACKGROUND));
        assertEquals(BACKGROUND, lower(BACKGROUND, LIVE));
        assertEquals(INTERACTIVE, lower(INTERACTIVE, INTERACTIVE));
    }

    @Test
    void aClassAskedForHoldsForItsWorkOnItsThreadAndIsGoneAfter() {
        assertEquals(Optional.empty(), requested());
        assertEquals(BACKGROUND, where(BACKGROUND, () -> requested().orElseThrow()));
        assertEquals(Optional.empty(), requested(), "gone after");
        var seen = new CopyOnWriteArrayList<Optional<Priority>>();
        where(BATCH, () -> seen.add(requested()));   // the Runnable form
        assertEquals(List.of(Optional.of(BATCH)), seen);
        assertEquals(Optional.empty(), requested());
    }

    /** However the work ends, the class before it is back: the enclosing one's, or none. */
    @Test
    void aThrowOutOfTheWorkStillPutsTheClassBack() {
        var e = assertThrows(IOException.class, () -> where(BATCH, () -> {
            throw new IOException("checked, and passed through as it is");
        }));
        assertEquals("checked, and passed through as it is", e.getMessage());
        assertEquals(Optional.empty(), requested());
        where(BATCH, () -> {
            assertThrows(IllegalStateException.class, () -> where(BACKGROUND, () -> {
                throw new IllegalStateException();
            }));
            assertEquals(Optional.of(BATCH), requested(), "the enclosing one's again");
        });
    }

    @Test
    void anotherThreadDoesntHaveIt() throws Exception {
        var other = new CopyOnWriteArrayList<Optional<Priority>>();
        where(BACKGROUND, () -> {
            Thread t = Thread.ofPlatform().start(() -> other.add(requested()));
            try { t.join(); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        });
        assertEquals(List.of(Optional.<Priority>empty()), other);
    }

    /** Decision 3 of #975: a class asked for lowers a call's own, never raises it. */
    @Test
    void aCallIsOnlyEverLoweredNeverRaised() {
        assertEquals(BATCH, forCall(BATCH), "nothing asked: its own");
        assertEquals(BACKGROUND, where(BACKGROUND, () -> forCall(LIVE)), "lowered");
        assertEquals(BATCH, where(INTERACTIVE, () -> forCall(BATCH)), "not raised");
        assertEquals(BATCH, where(LIVE, () -> forCall(BATCH)), "not raised");
        assertEquals(INTERACTIVE, where(INTERACTIVE, () -> forCall(LIVE)));
    }

    /**
     * A where inside another lowers it further, but can't raise it: a library inside a background job stays
     * background.
     */
    @Test
    void aWhereInsideAnotherCanOnlyLowerIt() {
        assertEquals(BACKGROUND, where(BACKGROUND, () -> where(INTERACTIVE, () -> requested().orElseThrow())));
        assertEquals(BACKGROUND, where(BATCH, () -> where(BACKGROUND, () -> requested().orElseThrow())));
        assertEquals(BACKGROUND, where(BACKGROUND, () -> where(LIVE, () -> forCall(LIVE))));
    }

    @Test
    void eachClassHasItsNameOnTheWire() {
        for (Priority p : values()) {
            assertEquals(p.name().toLowerCase(java.util.Locale.ROOT), p.wire());
            assertEquals(Optional.of(p), fromWire(p.wire()));
            assertEquals(Optional.of(p), fromWire(" " + p.name() + " "), "in any case, spaces around");
        }
        assertEquals(Optional.empty(), fromWire("urgent"));
        assertEquals(Optional.empty(), fromWire("ınteractıve"), "a dotless i is no i");
        assertEquals(Optional.empty(), fromWire("lİve"), "nor a dotted capital one");
        assertEquals(Optional.empty(), fromWire("bacKground"), "nor a Kelvin sign a k, though it lowercases to one");
        assertEquals(Optional.empty(), fromWire(""));
        assertEquals(Optional.empty(), fromWire(null));
        assertEquals("X-Fornax-Priority", HEADER);
    }

    /**
     * The async defaults that run their calls on a thread of their own run them at the class asked for as they were
     * made, as a provider's own async calls do: in-process, a {@link Speaker}'s {@code speakAsync} is this default, so
     * without it a background stream of speech would be spoken as live work.
     */
    @Test
    void theAsyncDefaultsRunAtTheClassAskedForAsTheyAreMade() throws Exception {
        var seen = new CopyOnWriteArrayList<Optional<Priority>>();
        Speaker speaker = new Speaker() {
            @Override public String id() { return "a speaker"; }
            @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }
            @Override public Speech speak(String text, String voice, float speed) {
                seen.add(requested());
                return new Speech(new float[1], 24000);
            }
        };
        Transcriber transcriber = new Transcriber() {
            @Override public String id() { return "a transcriber"; }
            @Override public Set<Capability> capabilities() {
                return Set.of(Capability.TRANSCRIPTION);
            }
            @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
                seen.add(requested());
                return new Transcription("", null);
            }
        };
        where(BACKGROUND, () -> speaker.speakAsync("One. Two.", null, 0, 0, c -> {}))
                .get(5, TimeUnit.SECONDS);
        where(BATCH, () -> transcriber.transcribeAsync(new float[16], 16000, null, p -> {}))
                .get(5, TimeUnit.SECONDS);
        speaker.speakAsync("Three.", null, 0, 0, c -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(Optional.of(BACKGROUND), Optional.of(BACKGROUND), Optional.of(BATCH), Optional.empty()),
                seen);
    }

    /**
     * A remote call made where a class is asked for sends it, for the server to run it at; one made elsewhere
     * doesn't.
     */
    @Test
    void aRemoteServerSendsTheClassAskedFor() throws IOException {
        var sent = new CopyOnWriteArrayList<String>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // its handlers off the dispatcher thread, which stop joins with no timeout (#1290)
        http.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        http.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            String h = ex.getRequestHeaders().getFirst(HEADER);
            sent.add(h == null ? "none" : h);
            byte[] b = "{\"object\":\"list\",\"data\":[{\"index\":0,\"embedding\":[1.0]}]}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (var out = ex.getResponseBody()) { out.write(b); }
        });
        http.start();
        var server = new RemoteServer(URI.create("http://127.0.0.1:" + http.getAddress().getPort()), null);
        try {
            var model = server.new RemoteModel("an-embedder", EnumSet.of(Capability.EMBEDDING));
            model.embed(List.of("plain"));
            where(BACKGROUND, () -> model.embed(List.of("an index's")));
            where(INTERACTIVE, () -> model.embed(List.of("a search's")));
            assertEquals(List.of("none", "background", "interactive"), sent,
                    "the class asked for, as it is: the server lowers its calls to it, never raises them");
        } finally {
            server.close();
            http.stop(0);
            ((ExecutorService) http.getExecutor()).shutdownNow();
        }
    }
}
