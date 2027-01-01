package org.fornax4j.tts;

import org.fornax4j.Gate;
import org.fornax4j.GateProbe;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Model;
import org.fornax4j.api.Speaker;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelCatalog;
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
 * fornax-tts's entry points under a {@link Gate} ({@link GateProbe}'s rule): every public method of its provider and of
 * {@link Speaker}, driven or listed; each driven one decided on for its caller before its lease, sync and streamed, and
 * refused as the gate refuses it. No engine loads.
 */
class TtsGateCoverageTest {
    @TempDir Path dir;

    static final Map<String, GateProbe.Entry> DRIVEN = new LinkedHashMap<>();
    static final Map<String, String> NO_MODEL = new LinkedHashMap<>();

    static {
        Gate.Kind RUN = Gate.Kind.RUN;
        DRIVEN.put("Speaker.speak(String)", GateProbe.driven(p -> speaker(p).speak("Hi."), RUN));
        DRIVEN.put("Speaker.speak(String,String)", GateProbe.driven(p -> speaker(p).speak("Hi.", null), RUN));
        DRIVEN.put("Speaker.speak(String,String,float)", GateProbe.driven(p -> speaker(p).speak("Hi.", null, 0), RUN));
        DRIVEN.put("Speaker.speak(String,String,float,int)", GateProbe.driven(p -> speaker(p).speak("Hi.", null, 0, 16000), RUN));
        DRIVEN.put("Speaker.speakAsync(String,String,float,int,Consumer)",
                GateProbe.driven(p -> speaker(p).speakAsync("Hi.", null, 0, 0, c -> {}), RUN));
        NO_MODEL.put("Model.id()", "its name");
        NO_MODEL.put("Model.capabilities()", "its traits");
        NO_MODEL.put("Model.is(Class)", "its traits");
        NO_MODEL.put("Model.as(Class)", "a cast");
    }

    static Speaker speaker(GateProbe p) { return p.subject(Speaker.class); }

    /** A runtime over a model folder with Kokoro in it, a provider over it, and a probe of its gate. */
    GateProbe probe() {
        try {
            Path root = Files.createTempDirectory(dir, "probe");
            for (var part : ModelCatalog.require("kokoro").parts()) {
                Path f = root.resolve("models").resolve(part.primary().file());
                Files.createDirectories(f.getParent());
                Files.write(f, part.role().equals("mmproj") ? VoicesTest.mmproj("kokoro", "af_heart", VoicesTest.KOKORO)
                        : GgufHeaderTest.gguf("general.architecture", "kokoro"));
            }
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hf"))
                    .modelFolders(new ModelFolders(List.of(root.resolve("models")))).offline(true).token(null).build();
            SharedState shared = new SharedState();
            LocalRuntime runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
            TtsProvider provider = new TtsProvider(shared);
            return new GateProbe(runtime, provider.open("kokoro").as(Speaker.class), () -> {
                provider.close();
                shared.close();
            });
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test void everyEntryPointIsClassified() {
        GateProbe.classified(GateProbe.entryPoints(TtsProvider.class, Speaker.class, Model.class), DRIVEN, NO_MODEL);
    }

    @Test void eachIsDecidedOnForItsCallerAndRefusedAsTheGateRefuses() {
        assertEquals(List.of(), GateProbe.drive(this::probe, DRIVEN));
    }
}
