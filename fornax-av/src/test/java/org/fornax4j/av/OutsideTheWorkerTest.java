package org.fornax4j.av;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.fornax4j.Worker;
import org.junit.jupiter.api.Test;

/** No way to decode in this process, the options' checks, and the worker's hardening. Needs no ffmpeg. */
class OutsideTheWorkerTest {
    @Test void theWorkersServiceRefusesToRunHere() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new AvService(Confinement.DEFAULT.encode()));
        assertTrue(e.getMessage().contains("decodes only in its worker process"), e.getMessage());
    }

    @Test void theFormatsAreTheBuildsList() throws Exception {
        var p = new java.util.Properties();
        try (var in = java.nio.file.Files.newInputStream(java.nio.file.Path.of("../native/ffmpeg/allowlist.properties"))) { p.load(in); }
        assertEquals(java.util.Set.of(p.getProperty("demuxers").split(",")), AudioDecoder.formats().containers());
        assertEquals(java.util.Set.of(p.getProperty("decoders").split(",")), AudioDecoder.formats().codecs());
        assertTrue(Formats.build().describe().startsWith("this build reads the containers ogg, matroska, mp3, flac, wav (matroska is WebM too), with the codecs opus, vorbis"));
    }

    @Test void decodeOptionsAreChecked() {
        assertThrows(IllegalArgumentException.class, () -> Decode.DEFAULT.withSampleRate(10));
        assertThrows(IllegalArgumentException.class, () -> Decode.DEFAULT.withTimeLimit(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> Decode.DEFAULT.withMaxInputBytes(0));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Decode.DEFAULT.withContainers("mov"));
        assertTrue(e.getMessage().contains("'mov' isn't one of this build's containers: ogg, matroska, mp3, flac, wav"), e.getMessage());
        assertEquals(Decode.DEFAULT, Decode.DEFAULT.withContainers("ogg", "matroska", "mp3", "flac", "wav"), "all of the build's is the default");
        assertEquals(java.util.Set.of("ogg"), Decode.DEFAULT.withContainers("ogg").allowedContainers());
    }

    @Test void theWorkerIsHardened() {
        List<String> args = AudioDecoder.hardened(Worker.Options.DEFAULT).jvmArgs();
        assertTrue(args.contains("-Xmx256m") && args.contains("-XX:+UseSerialGC") && args.contains("-XX:+SuppressFatalErrorMessage"), args.toString());
        assertEquals("2", AudioDecoder.hardened(Worker.Options.DEFAULT).environment().get("MALLOC_ARENA_MAX"));
        List<String> own = AudioDecoder.hardened(Worker.Options.DEFAULT.withJvmArgs("-Xmx1g", "-XX:+UseG1GC")).jvmArgs();
        assertTrue(!own.contains("-Xmx256m") && !own.contains("-XX:+UseSerialGC") && own.contains("-Xmx1g"), own.toString());
        assertThrows(IllegalArgumentException.class, () -> Confinement.DEFAULT.withNativeMemory(1));
        Confinement c = Confinement.DEFAULT.withWhenUnconfined(Confinement.Unconfined.WARN).withMaxAllocation(64L << 20);
        Confinement back = Confinement.decode(c.encode());
        assertEquals(c.whenUnconfined(), back.whenUnconfined());
        assertEquals(c.maxAllocation(), back.maxAllocation());
        assertEquals(c.nativeMemory(), back.nativeMemory());
    }

    @Test void theStreamInputBudgetIsAnEighthOfTheWorkersHeapUnlessGiven() {
        assertEquals(32L << 20, AudioDecoder.open().streamInputBudget(), "an eighth of the default -Xmx256m");
        assertEquals(128L << 20, AudioDecoder.open(Worker.Options.DEFAULT.withJvmArgs("-Xmx1G")).streamInputBudget());
        assertEquals(8L << 20, AudioDecoder.open(Worker.Options.DEFAULT.withJvmArgs("-Xmx1g", "-XX:MaxHeapSize=64m")).streamInputBudget(), "the last one, as the JVM reads them");
        assertEquals(1000, AudioDecoder.open(Worker.Options.DEFAULT.withJvmArgs("-Xmx8000")).streamInputBudget(), "bytes");
        assertEquals(5000, AudioDecoder.open(Worker.Options.DEFAULT.withJvmArgs("-Xmx1g"), Confinement.DEFAULT.withStreamInputBudget(5000)).streamInputBudget(),
                "the Confinement's, when it gives one");
        assertEquals(0, Confinement.DEFAULT.streamInputBudget(), "0: an eighth of the heap");
        assertThrows(IllegalArgumentException.class, () -> Confinement.DEFAULT.withStreamInputBudget(-1));
    }
}
