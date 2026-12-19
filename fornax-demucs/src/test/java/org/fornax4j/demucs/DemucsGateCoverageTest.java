package org.fornax4j.demucs;

import org.fornax4j.Audio;
import org.fornax4j.Gate;
import org.fornax4j.GateProbe;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Model;
import org.fornax4j.api.StemSeparator;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.demucs.internal.Separations;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelFolders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * fornax-demucs' entry points under a {@link Gate} ({@link GateProbe}'s rule): every public method of
 * {@link DemucsProvider}, of the server's {@link Separations} and of {@link StemSeparator}, driven or listed; each driven
 * one decided on for its caller before its lease, and refused as the gate refuses it. No engine loads.
 */
class DemucsGateCoverageTest {
    @TempDir Path dir;

    /** What a probe drives: the provider, and a stems.cpp file by its path. */
    record Subject(DemucsProvider provider, String model) {}

    static final Map<String, GateProbe.Entry> DRIVEN = new LinkedHashMap<>();
    static final Map<String, String> NO_MODEL = new LinkedHashMap<>();

    static Subject s(GateProbe p) { return p.subject(Subject.class); }

    /** A second of a quiet tone, in stereo at 44.1 kHz. */
    static Audio song() {
        float[] tone = new float[44100];
        for (int i = 0; i < tone.length; i++) tone[i] = (float) (0.1 * Math.sin(2 * Math.PI * 440 * i / 44100.0));
        return Audio.ofMono(tone, 44100);
    }

    static {
        Gate.Kind RUN = Gate.Kind.RUN;
        DRIVEN.put("DemucsProvider.stems(String,Audio)", GateProbe.driven(p -> s(p).provider().stems(s(p).model(), song()), RUN));
        DRIVEN.put("Separations.stems(String,Audio)",
                GateProbe.driven(p -> ((Separations) s(p).provider()).stems(s(p).model(), song()), RUN));
        DRIVEN.put("Separations.stems(String,Track)",
                GateProbe.driven(p -> ((Separations) s(p).provider()).stems(s(p).model(), song().track()), RUN));
        DRIVEN.put("StemSeparator.separate(Track)", GateProbe.driven(p -> s(p).provider().open(s(p).model())
                .as(StemSeparator.class).separate(song().track()), RUN));
        NO_MODEL.put("Model.id()", "its name");
        NO_MODEL.put("Model.capabilities()", "its traits");
        NO_MODEL.put("Model.is(Class)", "its traits");
        NO_MODEL.put("Model.as(Class)", "a cast");
    }

    /** A runtime over its own folder, with a GGUF header as stems.cpp's converter writes HTDemucs', and nothing after it. */
    GateProbe probe() {
        try {
            Path root = Files.createTempDirectory(dir, "probe");
            String model = Files.write(root.resolve("separator.gguf"),
                    GgufHeaderTest.gguf("general.architecture", "htdemucs", "stems.model", "htdemucs")).toString();
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hf")).modelFolders(ModelFolders.none()).offline(true)
                    .token(null).build();
            SharedState shared = new SharedState();
            LocalRuntime runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
            DemucsProvider provider = new DemucsProvider(shared);
            return new GateProbe(runtime, new Subject(provider, model), () -> {
                provider.close();
                shared.close();
            });
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test void everyEntryPointIsClassified() {
        GateProbe.classified(GateProbe.entryPoints(DemucsProvider.class, Separations.class, StemSeparator.class, Model.class),
                DRIVEN, NO_MODEL);
    }

    @Test void eachIsDecidedOnForItsCallerAndRefusedAsTheGateRefuses() {
        assertEquals(List.of(), GateProbe.drive(this::probe, DRIVEN));
    }
}
