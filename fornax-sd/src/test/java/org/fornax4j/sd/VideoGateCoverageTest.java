package org.fornax4j.sd;

import org.fornax4j.Gate;
import org.fornax4j.GateProbe;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Model;
import org.fornax4j.api.VideoMaker;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.hub.FornaxHub;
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
 * fornax-sd's video entry points under a {@link Gate} ({@link GateProbe}'s rule): every public method of
 * {@link VideoProvider} and of {@link VideoMaker}, driven or listed; each driven one decided on for its caller before
 * its lease, and refused as the gate refuses it. No engine loads, and no ffmpeg runs: the request has no first or end
 * frame, and the mp4 would be made only after the lease.
 */
class VideoGateCoverageTest {
    @TempDir Path dir;

    static final String SET = "ltx-2.5-distilled";

    static final Map<String, GateProbe.Entry> DRIVEN = new LinkedHashMap<>();
    static final Map<String, String> NO_MODEL = new LinkedHashMap<>();

    static final VideoRequest CLIP = VideoRequest.of("a kiln").withSize(128, 128).withFrames(9).withFps(8).withSeed(7);

    static {
        Gate.Kind RUN = Gate.Kind.RUN;
        DRIVEN.put("VideoMaker.video(String)", GateProbe.driven(p -> maker(p).video("a kiln"), RUN));
        DRIVEN.put("VideoMaker.video(VideoRequest)", GateProbe.driven(p -> maker(p).video(CLIP), RUN));
        DRIVEN.put("VideoMaker.videoAsync(VideoRequest,Consumer)", GateProbe.driven(p -> maker(p).videoAsync(CLIP, x -> {}), RUN));
        NO_MODEL.put("Model.id()", "its name");
        NO_MODEL.put("Model.capabilities()", "its traits");
        NO_MODEL.put("Model.is(Class)", "its traits");
        NO_MODEL.put("Model.as(Class)", "a cast");
    }

    static VideoMaker maker(GateProbe p) { return p.subject(VideoProvider.class).open(SET).as(VideoMaker.class); }

    /** A runtime over a model folder with LTX 2.5 Distilled in it, and a provider over it whose engine never loads. */
    GateProbe probe() {
        try {
            Path root = Files.createTempDirectory(dir, "probe");
            for (var part : ModelCatalog.require(SET).parts()) {
                Path f = root.resolve("models").resolve(part.primary().file());
                Files.createDirectories(f.getParent());
                Files.writeString(f, part.role());
            }
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hf"))
                    .modelFolders(new ModelFolders(List.of(root.resolve("models")))).offline(true).token(null).build();
            SharedState shared = new SharedState();
            LocalRuntime runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
            VideoProvider provider = new VideoProvider(shared, f -> { throw new AssertionError("nothing loads"); },
                    () -> "ffmpeg");
            return new GateProbe(runtime, provider, () -> {
                provider.close();
                shared.close();
            });
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test void everyEntryPointIsClassified() {
        GateProbe.classified(GateProbe.entryPoints(VideoProvider.class, VideoMaker.class, Model.class), DRIVEN, NO_MODEL);
    }

    @Test void eachIsDecidedOnForItsCallerAndRefusedAsTheGateRefuses() {
        assertEquals(List.of(), GateProbe.drive(this::probe, DRIVEN));
    }
}
