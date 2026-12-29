package org.fornax4j;

import org.fornax4j.api.ListenEvent;
import org.fornax4j.api.ListenOptions;
import org.fornax4j.api.ListenProgress;
import org.fornax4j.api.Transcription;
import org.fornax4j.api.TranscriptionStream;
import org.fornax4j.api.internal.Clock;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.internal.StreamingResampler;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * A live transcription, whatever the engine: audio fed in pieces, a voice detector on every frame, and the speech read
 * again and again by a {@link WindowDecoder} as it grows, with what two readings agree on settled
 * ({@link LocalAgreement}). The engine reads whole windows from scratch, as it reads a clip; everything that makes it
 * live is here, so every engine listens the same way.
 *
 * <p><b>Time is the audio's.</b> Every time and every decision is counted in samples fed (at 16 kHz, once resampled),
 * never the clock: when to read again, when speech has ended, where a window is cut. The same audio gives the same
 * Finals however fast it arrives or the model runs; only how many Partials a slow model has time for differs.
 *
 * <p><b>What it keeps.</b> Half a second of audio before speech, so a word's start isn't clipped, and the speech since
 * (the utterance), up to the model's window. Silence before speech is dropped as it goes. While the speaker is quiet
 * the model isn't run at all.
 *
 * <p><b>When it reads.</b> While speech goes on: 160 ms after it starts, then every 400 ms of new audio, each time from
 * the utterance's start to now, giving a Partial. A model that falls behind skips the readings it missed: the next
 * takes all the new audio at once. When speech stops, the utterance up to 200 ms after it (less, if a sound comes
 * sooner) is read once, ahead of time, so that the Final is ready the moment the silence reaches the endpointing time;
 * speech that starts again first throws that reading away. A window that fills (30 s of speech without such a pause)
 * is cut at the end of its last settled word, and the rest goes on in the next, from the next word's lead-in if a
 * silence comes first. Every path reads by one rule ({@link #heard}): a reading never starts more than the lead-in
 * before speech, never runs past its tail, and audio with no speech in it isn't read at all.
 *
 * <p><b>Flushing.</b> {@link #finish()} is a marker in the audio, taken in its turn: the utterance so far is settled
 * there, up to the last sample fed (less the resampler's millisecond or two of lag at another rate, which goes with
 * the audio after), and the stream goes on. Speech still going on at the marker goes on as a new utterance from it;
 * the next utterance never reaches back, by its lead-in, into audio already settled. In a silence, the last two
 * frames aren't settled, as the detector may yet hear speech start in them.
 *
 * <p><b>Threads.</b> {@link #feed} only queues the audio. A worker thread of its own (8 MB of stack, as a model's
 * thread has, since engines recurse deeply in native code) resamples, detects and decodes; {@link EventDelivery}'s
 * thread runs the callback. The audio queued and the window together are held to the memory the stream holds ({@link
 * #heldFrames}): past it the stream fails, rather than grow without bound behind a model too slow for it.
 *
 * <p><b>Keeping up.</b> {@link #backlog()} is the audio fed less the audio the detector has heard ({@link #now}): what
 * is queued, plus a read the worker is stuck in, as the audio piles up behind it. The window kept for reading isn't
 * owed, and silence is heard as it comes, so a stream that keeps up stays near zero. With {@link
 * ListenOptions#onProgress} the shared {@link Clock} asks for it every {@link ListenOptions#progressEvery}, and the
 * event thread tells it, in a slot of its own ({@link EventDelivery#progress}): so a worker stuck in a read is still
 * reported, the callback sees one thread, and a slow callback is given the latest report once, its Partials still
 * replaced by the next.
 */
final class Listening implements TranscriptionStream {
    /** The rate the detector and the decoder take. */
    static final int RATE = 16_000;
    /** The longest window the decoder reads: Whisper's. */
    static final int WINDOW_SECONDS = 30;
    /** How far behind the audio the stream may fall before it fails: as much again as the window. */
    static final int BACKLOG_SECONDS = 30;
    /** Audio kept before speech starts, so the first word isn't clipped. */
    static final int LEAD_IN = RATE / 2;
    /** New audio between readings while speech goes on. */
    static final int STEP = RATE * 400 / 1000;
    /** Speech before the first reading. */
    static final int FIRST_STEP = RATE * 160 / 1000;
    /** Audio after speech stops that its Final reads, for the end of the last word. */
    static final int TAIL = RATE / 5;
    /** The earlier text a reading's prompt carries: about 150 tokens. */
    static final int CONTEXT_CHARS = 600;
    /** A Final must cover this much before its detected language is kept for the rest of the stream. */
    static final int LANGUAGE_SAMPLES = 2 * RATE;
    /** The least a cut window moves on, so that a window cut early is never cut again at once. */
    static final int MIN_CUT = RATE;
    /** The most of the resampled audio taken in at once, so a large feed doesn't swell the window past its size. */
    private static final int SLICE = RATE;

    /** A {@link WindowDecoder} that {@link #close} can stop. */
    interface Decoder extends WindowDecoder {
        /**
         * Stops a decode under way, and refuses any after it: called from any thread, once the stream is closed or
         * has failed. A stopped decode throws.
         */
        void stop();
    }

    /** The audio, in frames at {@code sampleRate}, a stream holds at most: its window, and its backlog. */
    static long heldFrames(int sampleRate) { return (long) (WINDOW_SECONDS + BACKLOG_SECONDS) * sampleRate; }

    private final Decoder decoder;
    private final SpeechProbabilities vad;
    private final ListenOptions options;
    private final Runnable onClosed;
    private final int window;
    private final long capacity;
    private final Thread worker;
    private final EventDelivery delivery;

    private final Object lock = new Object();
    /** Audio ({@code float[]}) and flushes ({@link Flush}), in the order the caller gave them: guarded by lock. */
    private final ArrayDeque<Object> inbound = new ArrayDeque<>();
    private long inboundFrames;                                       // guarded by lock: the audio's
    /** All the audio fed, in frames at the caller's rate: written under lock, read by {@link #backlog} without it. */
    private volatile long fedFrames;
    /** The progress telling scheduled on the {@link Clock}, cancelled once the stream stops; null for none. */
    private volatile ScheduledFuture<?> progress;
    /** The flushes asked for whose futures haven't completed: guarded by lock. */
    private final List<CompletableFuture<Void>> flushes = new ArrayList<>();
    private boolean closed;                                           // guarded by lock
    private Throwable failure;                                        // guarded by lock
    /** Whether the failure's Failed has been given, and the flushes waiting then failed after it: guarded by lock. */
    private boolean failureGiven;

    /** A {@link #finish()} in the audio: its future completes once what came before it is settled and given. */
    private record Flush(CompletableFuture<Void> done) {}
    /** The worker's buffer, in samples at 16 kHz: counted against {@link #capacity} with the audio queued. */
    private volatile long buffered;

    // ---- the worker's own ----
    private final StreamingResampler resampler;
    private final Endpointing endpointing;
    private final LocalAgreement agreement = new LocalAgreement();
    /** The audio kept, at 16 kHz: {@code buffer[0]} is sample {@link #bufferStart} of the stream. */
    private float[] buffer = new float[RATE];
    private int bufferLength;
    private long bufferStart;
    /** The audio the detector has heard: everything up to here. Written by the worker only; read by {@link #backlog}. */
    private volatile long now;
    /** Whether an utterance is open, and where its window starts. */
    private boolean open;
    private long windowStart;
    private boolean speech;
    /** The end of the audio settled so far: an utterance's lead-in never reaches back before it. */
    private long settledTo;
    /** Where the last speech ended, and where to read it ahead of its endpoint. */
    private long readAheadAt;
    /** The end of the last frame the detector heard as speech, during speech: a reading must reach past it. */
    private long voicedTo;
    private long nextPartial;
    /** The utterance read ahead of its endpoint, while no speech has started since; null otherwise. */
    private Heard ahead;
    /** The language readings are in: the caller's, or the one detected once a Final is long enough; null to detect. */
    private String language;
    /** The text of the Finals so far, its last {@link #CONTEXT_CHARS} at most. */
    private String said = "";

    /**
     * @param name     the threads' name: the worker's, and with {@code -events} the callback's
     * @param onClosed run once the stream is done with the model, closed or failed: to give back what it holds
     */
    Listening(String name, Decoder decoder, SpeechProbabilities vad, ListenOptions options, Consumer<ListenEvent> onEvent,
              Runnable onClosed) {
        this(name, decoder, vad, options, onEvent, onClosed, WINDOW_SECONDS, BACKLOG_SECONDS);
    }

    /** With a window and a backlog of their own, for tests. */
    Listening(String name, Decoder decoder, SpeechProbabilities vad, ListenOptions options, Consumer<ListenEvent> onEvent,
              Runnable onClosed, int windowSeconds, int backlogSeconds) {
        this.decoder = Objects.requireNonNull(decoder, "decoder");
        this.vad = Objects.requireNonNull(vad, "vad");
        this.options = Objects.requireNonNull(options, "options");
        this.onClosed = Objects.requireNonNull(onClosed, "onClosed");
        this.window = windowSeconds * RATE;
        this.capacity = (long) (windowSeconds + backlogSeconds) * options.sampleRate();
        this.resampler = new StreamingResampler(options.sampleRate(), RATE);
        this.endpointing = new Endpointing(vad.frameSamples(), options.endpointingMs());
        this.language = options.language();
        this.delivery = new EventDelivery(name + "-events", onEvent, this::fail);
        this.worker = Thread.ofPlatform().name(name).daemon(true).stackSize(8L << 20).unstarted(this::work);
    }

    /**
     * Starts its threads: separate from the constructor, so that no thread sees it half made. One that fails to start
     * (no thread to be had) closes the stream, and gives back what it holds, as the worker would have, then throws.
     */
    Listening start() {
        try {
            delivery.start();
            worker.start();
            if (options.onProgress() != null) {
                long every = options.progressEvery().toNanos();
                progress = Clock.shared().scheduleWithFixedDelay(this::tellProgress, every, every, TimeUnit.NANOSECONDS);
                synchronized (lock) { if (!going()) stopProgress(); }   // stopped before it was scheduled
            }
        } catch (RuntimeException | Error e) {   // the worker never ran: its finally is done here
            try { close(); }
            finally {
                try { vad.close(); }
                finally { onClosed.run(); }
            }
            throw e;
        }
        return this;
    }

    // ---- TranscriptionStream ----

    @Override public void feed(float[] samples) {
        Requests.audio(samples, options.sampleRate());
        float[] copy = samples.clone();
        StreamOverflowException overflow = null;
        synchronized (lock) {
            if (closed) throw new IllegalStateException("this transcription stream is closed");
            if (failure != null) return;   // its Failed says why already
            inbound.addLast(copy);
            inboundFrames += copy.length;
            fedFrames += copy.length;
            if (inboundFrames + buffered * options.sampleRate() / RATE > capacity)
                overflow = new StreamOverflowException(String.format(Locale.ROOT, "the transcription fell behind the "
                        + "audio by %.1f s, more than this stream's memory allows", inboundFrames / (double) options.sampleRate()));
            else lock.notifyAll();
        }
        if (overflow != null) fail(overflow);
    }

    @Override public CompletableFuture<Void> finish() {
        CompletableFuture<Void> done = new CompletableFuture<>();
        synchronized (lock) {
            if (closed) throw new IllegalStateException("this transcription stream is closed");
            if (failure != null && failureGiven) return CompletableFuture.failedFuture(failure);
            flushes.add(done);   // failed, its Failed not given yet: it fails after it, as those asked before do
            if (failure == null) inbound.addLast(new Flush(done));
            lock.notifyAll();
        }
        return done.copy();
    }

    @Override public void close() {
        List<CompletableFuture<Void>> waiting;
        Throwable failed;
        synchronized (lock) {
            failed = failure;   // failed, its Failed perhaps not given yet: the futures fail with it, as they would have
            closed = true;
            inbound.clear();
            inboundFrames = 0;
            waiting = List.copyOf(flushes);
            flushes.clear();
            lock.notifyAll();
        }
        stopProgress();
        decoder.stop();
        delivery.close();
        for (var f : waiting)
            f.completeExceptionally(failed != null ? failed : new CancellationException("the transcription stream was closed"));
        if (Thread.currentThread() != worker && !delivery.isDeliveryThread()) ModelThread.joinUninterruptibly(worker);
    }

    /**
     * Ends the stream with {@code error}, as its last event, unless it is closed or failed already: the audio queued
     * is dropped, a decode under way stopped, and the futures of {@link #finish()}es not yet done, those asked for
     * until then included, fail once the Failed is given (or at a {@link #close()} that drops it first).
     */
    private void fail(Throwable error) {
        synchronized (lock) {
            if (closed || failure != null) return;
            failure = error;
            inbound.clear();
            inboundFrames = 0;
            lock.notifyAll();
        }
        stopProgress();
        decoder.stop();
        delivery.event(new ListenEvent.Failed(error));
        delivery.then(() -> {   // kept in flushes until now, for a close() that drops this step
            List<CompletableFuture<Void>> waiting;
            synchronized (lock) {
                failureGiven = true;
                waiting = List.copyOf(flushes);
                flushes.clear();
            }
            waiting.forEach(f -> f.completeExceptionally(error));
        });
        delivery.end();
    }

    /**
     * The audio fed that the detector hasn't heard yet: zero once closed or failed. Converted to 16 kHz as it is read,
     * so a caller's rate doesn't scale it; and the two counts, written on different threads, can be read a feed or a
     * frame apart, so it never goes below zero. The resampler's few milliseconds of lag count in it.
     */
    @Override public Optional<Duration> backlog() {
        return Optional.of(duration(owed(now)));
    }

    /** {@link #backlog()} in samples at 16 kHz, against {@code heard}: zero once stopped. */
    private long owed(long heard) {
        synchronized (lock) { if (!going()) return 0; }
        return behind(fedFrames, options.sampleRate(), heard);
    }

    /** The audio fed, at {@code rate}, less that heard, at 16 kHz: never below zero, as the two may be read apart. */
    static long behind(long fedFrames, int rate, long heard) { return Math.max(0, fedFrames * RATE / rate - heard); }

    /** The progress telling: from the {@link Clock}, handed to the event thread, which reads and tells it there. */
    private void tellProgress() {
        synchronized (lock) { if (!going()) return; }
        delivery.progress(() -> {   // in place of one still waiting
            synchronized (lock) { if (!going()) return; }   // stopped meanwhile
            try {
                long heard = now;   // read once, so the report agrees with itself
                options.onProgress().accept(new ListenProgress(duration(owed(heard)), duration(heard)));
            } catch (RuntimeException | Error t) { fail(t); }   // as the event callback's own throw fails the stream
        });
    }

    /** Whether a progress telling is scheduled and not cancelled, for tests. */
    boolean tellingProgress() {
        ScheduledFuture<?> p = progress;
        return p != null && !p.isDone();
    }

    private void stopProgress() {
        ScheduledFuture<?> p = progress;
        if (p != null) p.cancel(false);
    }

    /** Samples at 16 kHz as a duration: 62.5 µs each. */
    private static Duration duration(long samples) { return Duration.ofNanos(samples * (1_000_000_000L / RATE)); }

    // ---- the worker ----

    private void work() {
        try {
            while (true) {
                Object next;
                boolean caughtUp;
                synchronized (lock) {
                    while (inbound.isEmpty() && going()) {
                        try { lock.wait(); } catch (InterruptedException ignored) {}
                    }
                    if (!going()) return;
                    next = inbound.pollFirst();
                    if (next instanceof float[] chunk) inboundFrames -= chunk.length;
                    caughtUp = inbound.isEmpty();
                }
                if (next instanceof Flush f) {
                    flush(f.done());
                    continue;
                }
                take(resampler.feed((float[]) next));
                if (caughtUp) partial();
            }
        } catch (Throwable t) {
            fail(t);   // nothing, if it was stopped by close() or another failure
        } finally {
            try { vad.close(); }
            finally { onClosed.run(); }
        }
    }

    /** Whether it is neither closed nor failed. Caller holds lock. */
    private boolean going() { return !closed && failure == null; }

    /** Takes in resampled audio, a slice at a time, through the detector, acting on what it hears. */
    private void take(float[] pcm) {
        for (int from = 0; from < pcm.length; from += SLICE) {
            append(pcm, from, Math.min(pcm.length, from + SLICE));
            int fs = vad.frameSamples();
            long whole = (bufferEnd() - now) / fs * fs;
            if (whole > 0) {
                int at = (int) (now - bufferStart);
                float[] p = vad.probs(Arrays.copyOfRange(buffer, at, at + (int) whole));
                if (p.length != whole / fs)
                    throw new IllegalStateException("the voice detector gave " + p.length + " probabilities for "
                            + whole / fs + " frames");
                for (float probability : p) {
                    if (!endpointing.speech() && probability >= Endpointing.ON)   // the tail stops short of the next
                        readAheadAt = Math.min(readAheadAt, now - fs);           // sound, which may start a frame early
                    now += fs;
                    for (Endpointing.Change c : endpointing.frame(probability)) change(c);
                    if (endpointing.speech() && probability >= Endpointing.OFF) voicedTo = now;
                    afterFrame();
                }
            }
            if (!open) trim(now - LEAD_IN - fs);   // silence before speech: only the lead-in is kept
        }
    }

    private void change(Endpointing.Change c) {
        switch (c.kind()) {
            case STARTED -> {
                delivery.event(new ListenEvent.SpeechStarted(seconds(c.at())));
                speech = true;
                ahead = null;   // the speaker went on: what was read ahead is cut short
                if (!open || !voiced(windowStart)) {   // a window with no speech in it yet starts at this one's lead-in
                    windowStart = Math.max(open ? windowStart : Math.max(bufferStart, settledTo), c.at() - LEAD_IN);
                    open = true;
                    trim(windowStart);
                    agreement.reset();
                }
                nextPartial = now + FIRST_STEP;
            }
            case ENDED -> {
                delivery.event(new ListenEvent.SpeechEnded(seconds(c.at())));
                speech = false;
                Integer ms = options.endpointingMs();
                readAheadAt = c.at() + (ms == null ? TAIL : Math.min(TAIL, ms * (RATE / 1000)));
            }
            case ENDPOINT -> {
                if (!open) return;
                Heard h = heard(now);
                if (h == null) h = nothing(windowStart);   // a turn whose words are settled already ends with none
                settle(h, h.decoded.words(), h.to, true);
                open = false;
                ahead = null;
            }
        }
    }

    /**
     * After each frame: a full window is cut, and the end of speech is read ahead of its endpoint. A window that fills
     * after the speech has ended is settled whole, up to its tail ({@link #heard}), so the silence after it is never
     * read: with no endpointing the utterance is closed; with it, the utterance goes on, empty, to the endpoint that
     * ends the turn, unless speech starts again first, which starts the window afresh at its lead-in.
     */
    private void afterFrame() {
        if (!open) return;
        if (now - windowStart >= window - STEP) {
            if (speech) cut();
            else {
                Heard h = heard(now);
                if (h != null) settle(h, h.decoded.words(), h.to, false);
                ahead = null;
                if (options.endpointingMs() == null) open = false;
                else {   // its endpoint, still to come, ends the turn with what follows: none of the speech
                    windowStart = Math.max(windowStart, Math.min(readAheadAt, now));
                    trim(windowStart);
                    agreement.reset();
                }
            }
        }
        else if (!speech && ahead == null && options.endpointingMs() != null && now >= readAheadAt)
            ahead = heard(now);   // the speech up to its tail; nothing, if the window has none
    }

    /** Once the worker has caught up with the audio: a Partial, if one is due. */
    private void partial() {
        if (!options.interim() || !open || !speech || now < nextPartial) return;
        Heard h = heard(now);
        if (h == null) return;   // no speech in the window yet, since a cut or a finish()
        agreement.hypothesis(h.decoded.words(), seconds(h.to - h.from - STEP));   // as a cut, none that may be cut off
        delivery.event(new ListenEvent.Partial(text(agreement.guess(h.decoded.words())), seconds(h.from), seconds(h.to)));
        nextPartial = now + STEP;
    }

    /**
     * A full window: settled up to the end of its last committed word, else of the last word read now that ends clear
     * of the window's end (a word that runs into it may be cut off), else of none of them, so long as that moves the
     * window on by {@link #MIN_CUT}; else all of it. The rest is read again in the next window, which starts there, or
     * after a silence at the lead-in of the first word after it, so it never starts with more silence than speech has.
     */
    private void cut() {
        Heard h = heard(now);   // never nothing: a full window of speech
        List<Transcription.Word> committed = agreement.committed(), heard = h.decoded.words();
        List<Transcription.Word> words = heard;
        long cutAt = now;
        int clear = heard.size();
        while (clear > 0 && windowStart + samples(heard.get(clear - 1).end()) > now - STEP) clear--;
        for (List<Transcription.Word> settled : List.of(committed, heard.subList(0, clear), List.<Transcription.Word>of())) {
            long at = settled.isEmpty() ? 0 : samples(settled.getLast().end());
            for (Transcription.Word w : heard)   // the first word after them, by its middle, as agreement goes on
                if (samples((w.start() + w.end()) / 2) > at) {
                    at = Math.max(at, samples(w.start()) - LEAD_IN);
                    break;
                }
            if (at >= MIN_CUT) {
                words = settled;
                cutAt = windowStart + at;
                break;
            }
        }
        cutAt = Math.min(cutAt, now);
        settle(h, words, cutAt, false);
        windowStart = cutAt;
        trim(windowStart);
        agreement.reset();
        ahead = null;
        nextPartial = now;
    }

    /**
     * A {@link #finish()}: the utterance so far is settled up to the last sample taken in (in a silence, up to its last
     * two frames, in which speech may yet start), and {@code done} completes once that Final is given (at once, after
     * the events before it, when there is none: no speech since the last, or no words in it). Speech going on at the
     * marker goes on as a new utterance from there.
     */
    private void flush(CompletableFuture<Void> done) {
        if (open) {
            long end = bufferEnd();
            Heard h = heard(end);
            if (h != null) settle(h, h.decoded.words(), h.to, false);   // no speech since the last: no Final
            // past what was read ahead: the silence after it too, all but the frames in which the detector may yet
            // hear speech start
            settledTo = Math.max(settledTo, speech ? end : Math.min(end, now - (long) Endpointing.START_FRAMES * vad.frameSamples()));
            agreement.reset();
            ahead = null;
            open = speech;
            if (open) {
                windowStart = end;
                trim(Math.min(windowStart, now));   // the detector hasn't heard past now
                nextPartial = now + FIRST_STEP;
            }
        }
        // failed meanwhile by the callback, on a Final given before this step: fail() fails it instead
        delivery.then(() -> {
            synchronized (lock) { if (failure != null || !flushes.remove(done)) return; }
            done.complete(null);
        });
    }

    // ---- reading and settling ----

    /** A reading of the audio from {@code from} to {@code to}: its words timed from {@code from}. */
    private record Heard(WindowDecoder.Decoded decoded, long from, long to) {}

    /**
     * The one rule for what a reading may cover, whichever path reads (a Partial, a cut, the read ahead, an endpoint, a
     * window full after speech, a finish()): from {@link #windowStart}, which never reaches before the speech's
     * lead-in nor into audio settled already, to {@code upTo} while speech goes on, or once it has ended to no further
     * than its tail ({@link #readAheadAt}), so the silence after speech is never read. A span with less than a frame
     * the detector heard as speech in it is nothing: null, not read at all, and so no Final. A span the reading ahead
     * covers exactly is that reading, not read again.
     *
     * @param upTo the end of the audio the caller would settle or show: {@link #now}, or at a finish() all taken in
     * @throws CancellationException once the stream is closed or has failed
     */
    private Heard heard(long upTo) {
        long from = windowStart, to = speech ? upTo : Math.min(upTo, readAheadAt);
        if (to - from < vad.frameSamples() || !voiced(from)) return null;
        if (ahead != null && ahead.from == from && ahead.to == to) return ahead;
        synchronized (lock) { if (!going()) throw new CancellationException("the transcription stream was stopped"); }
        float[] pcm = Arrays.copyOfRange(buffer, (int) (from - bufferStart), (int) (to - bufferStart));
        return new Heard(decoder.decode(pcm, prompt(), language), from, to);
    }

    /** Whether the audio after {@code from} has a frame of speech in it, as the detector heard it. */
    private boolean voiced(long from) { return voicedTo - from >= vad.frameSamples(); }

    /** A reading of nothing, at {@code at}: for an endpoint whose turn has no words left to settle. */
    private static Heard nothing(long at) { return new Heard(new WindowDecoder.Decoded(List.of(), null), at, at); }

    /**
     * Gives a Final of {@code words} of a reading, up to {@code end}, and keeps its text and language for later
     * readings. A Final with no words is given only where it ends a turn: elsewhere, a reading with none settles its
     * audio without one.
     */
    private void settle(Heard h, List<Transcription.Word> words, long end, boolean endOfSpeech) {
        double base = seconds(h.from);
        List<Transcription.Word> timed = new ArrayList<>(words.size());
        for (Transcription.Word w : words)
            timed.add(new Transcription.Word(w.text(), base + w.start(), base + w.end(), w.probability()));
        String text = text(words);
        String heardIn = h.decoded.language() != null ? h.decoded.language() : language;
        if (endOfSpeech || !text.isEmpty())
            delivery.event(new ListenEvent.Final(new Transcription(text, heardIn, timed), base, seconds(end), endOfSpeech));
        if (!text.isEmpty()) {
            String all = said.isEmpty() ? text : said + " " + text;
            if (all.length() > CONTEXT_CHARS) {   // its last characters, from a word's start
                all = all.substring(all.length() - CONTEXT_CHARS);
                int space = all.indexOf(' ');
                all = space < 0 ? "" : all.substring(space + 1);
            }
            said = all;
        }
        if (language == null && heardIn != null && end - h.from >= LANGUAGE_SAMPLES) language = heardIn;
        settledTo = Math.max(settledTo, end);
    }

    /** The prompt for a reading: the text said so far, then the vocabulary, as whisper weighs the last most. */
    private String prompt() {
        String vocabulary = String.join(", ", options.vocabulary());
        if (said.isEmpty()) return vocabulary.isEmpty() ? null : vocabulary;
        return vocabulary.isEmpty() ? said : said + " " + vocabulary;
    }

    private static String text(List<Transcription.Word> words) {
        StringBuilder b = new StringBuilder();
        for (Transcription.Word w : words) {
            if (!b.isEmpty()) b.append(' ');
            b.append(w.text());
        }
        return b.toString();
    }

    // ---- the buffer ----

    private long bufferEnd() { return bufferStart + bufferLength; }

    /** The audio it keeps now, in samples at 16 kHz: for tests, that it stays within its window. */
    long bufferedSamples() { return buffered; }

    /** Where the reading under way starts, in samples at 16 kHz: for tests, called by the decoder on the worker. */
    long windowStart() { return windowStart; }

    private void append(float[] pcm, int from, int to) {
        int n = to - from;
        if (bufferLength + n > buffer.length) buffer = Arrays.copyOf(buffer, Math.max(bufferLength + n, 2 * buffer.length));
        System.arraycopy(pcm, from, buffer, bufferLength, n);
        bufferLength += n;
        buffered = bufferLength;
    }

    /** Drops the audio before {@code keepFrom}. */
    private void trim(long keepFrom) {
        long drop = Math.min(keepFrom - bufferStart, bufferLength);
        if (drop <= 0) return;
        System.arraycopy(buffer, (int) drop, buffer, 0, bufferLength - (int) drop);
        bufferLength -= (int) drop;
        bufferStart += drop;
        buffered = bufferLength;
    }

    private static double seconds(long samples) { return samples / (double) RATE; }

    private static long samples(double seconds) { return Math.round(seconds * RATE); }
}
