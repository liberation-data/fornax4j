package org.fornax4j.whisper;

import org.fornax4j.Audio;
import org.fornax4j.Gate;
import org.fornax4j.GateProbe;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Model;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.hub.FornaxHub;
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
 * fornax-whisper's entry points under a {@link Gate} ({@link GateProbe}'s rule): every public method of
 * {@link WhisperProvider} and of {@link Transcriber}, driven or listed; each driven one decided on for its caller before
 * its lease, and refused as the gate refuses it. No engine loads.
 */
class WhisperGateCoverageTest {
    @TempDir Path dir;

    /** What a probe drives: the provider, and a whisper.cpp file by its path. */
    record Subject(WhisperProvider provider, String model) {}

    static final Map<String, GateProbe.Entry> DRIVEN = new LinkedHashMap<>();
    static final Map<String, String> NO_MODEL = new LinkedHashMap<>();

    static final float[] SECOND = new float[16000];

    static Subject s(GateProbe p) { return p.subject(Subject.class); }

    static Transcriber transcriber(GateProbe p) { return s(p).provider().open(s(p).model()).as(Transcriber.class); }

    static {
        Gate.Kind RUN = Gate.Kind.RUN;
        DRIVEN.put("Transcriber.transcribe(float[],int)", GateProbe.driven(p -> transcriber(p).transcribe(SECOND, 16000), RUN));
        DRIVEN.put("Transcriber.transcribe(float[],int,String)",
                GateProbe.driven(p -> transcriber(p).transcribe(SECOND, 16000, null), RUN));
        DRIVEN.put("Transcriber.transcribeAsync(float[],int,String,Consumer)",
                GateProbe.driven(p -> transcriber(p).transcribeAsync(SECOND, 16000, null, x -> {}), RUN));
        DRIVEN.put("WhisperProvider.transcriptAsync(String,Audio,String,String,Consumer)", GateProbe.driven(p -> s(p).provider()
                .transcriptAsync(s(p).model(), Audio.ofMono(SECOND, 16000), null, null, x -> {}), RUN));
        NO_MODEL.put("Transcriber.listen(ListenOptions,Consumer)", "not driven here: its voice detector loads in the "
                + "engine once its files are given (LocalRuntime.companionForCall, driven in fornax-core's "
                + "GateCoverageTest), before the model's lease; it then leases through call() as the others do");
        NO_MODEL.put("Model.id()", "its name");
        NO_MODEL.put("Model.capabilities()", "its traits");
        NO_MODEL.put("Model.is(Class)", "its traits");
        NO_MODEL.put("Model.as(Class)", "a cast");
    }

    GateProbe probe() {
        try {
            Path root = Files.createTempDirectory(dir, "probe");
            String model = Files.writeString(root.resolve("my-whisper.bin"), "not loaded").toString();
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hf")).modelFolders(ModelFolders.none()).offline(true)
                    .token(null).build();
            SharedState shared = new SharedState();
            LocalRuntime runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
            WhisperProvider provider = new WhisperProvider(shared);
            return new GateProbe(runtime, new Subject(provider, model), () -> {
                provider.close();
                shared.close();
            });
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test void everyEntryPointIsClassified() {
        GateProbe.classified(GateProbe.entryPoints(WhisperProvider.class, Transcriber.class, Model.class), DRIVEN, NO_MODEL);
    }

    @Test void eachIsDecidedOnForItsCallerAndRefusedAsTheGateRefuses() {
        assertEquals(List.of(), GateProbe.drive(this::probe, DRIVEN));
    }
}
