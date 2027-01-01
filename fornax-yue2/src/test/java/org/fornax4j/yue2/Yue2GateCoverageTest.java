package org.fornax4j.yue2;

import org.fornax4j.Gate;
import org.fornax4j.GateProbe;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Model;
import org.fornax4j.api.SongMaker;
import org.fornax4j.api.SongRequest;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.internal.SongProvider;
import org.fornax4j.internal.Songs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * fornax-yue2's entry points under a {@link Gate} ({@link GateProbe}'s rule): every public method of
 * {@link Yue2Provider}, of the {@link SongProvider} it extends and the server's {@link Songs}, and of {@link SongMaker},
 * driven or listed; each driven one decided on for its caller before its lease, and refused as the gate refuses it. No
 * engine loads: the set's files are stand-ins, with only the header figures its sizing reads, and nothing is read before
 * the decision.
 */
class Yue2GateCoverageTest {
    @TempDir Path dir;

    static final String SET = "yue2";

    /** YuE2-3B-Q8_0.gguf's yue2.config_json. */
    static final String CONFIG = "{\"num_hidden_layers\": 28, \"num_attention_heads\": 16, \"num_key_value_heads\": 8, "
            + "\"head_dim\": 128, \"hidden_size\": 2048, \"intermediate_size\": 6144, \"vocab_size\": 184704, "
            + "\"max_position_embeddings\": 24576}";

    static final Map<String, GateProbe.Entry> DRIVEN = new LinkedHashMap<>();
    static final Map<String, String> NO_MODEL = new LinkedHashMap<>();

    static final SongRequest SONG = SongRequest.of("folk").withLyrics("[verse]\nla la").withSeconds(1).withSeed(7);
    static final Songs.Request REQUEST = Songs.Request.of(SONG);

    static {
        Gate.Kind RUN = Gate.Kind.RUN;
        DRIVEN.put("SongProvider.song(String,Request)", GateProbe.driven(p -> provider(p).song(SET, REQUEST), RUN));
        DRIVEN.put("Songs.song(String,Request)", GateProbe.driven(p -> ((Songs) provider(p)).song(SET, REQUEST), RUN));
        DRIVEN.put("Songs.song(String,SongRequest)", GateProbe.driven(p -> provider(p).song(SET, SONG), RUN));
        DRIVEN.put("SongMaker.song(String)", GateProbe.driven(p -> maker(p).song("folk"), RUN));
        DRIVEN.put("SongMaker.song(SongRequest)", GateProbe.driven(p -> maker(p).song(SONG), RUN));
        DRIVEN.put("SongMaker.songAsync(SongRequest)", GateProbe.driven(p -> maker(p).songAsync(SONG), RUN));
        NO_MODEL.put("Yue2Provider.checkRequest(Request)", "the request checked on its own, before anything is looked up");
        NO_MODEL.put("Songs.checkRequest(Request)", "the request checked on its own, before anything is looked up");
        NO_MODEL.put("Songs.engines()", "the engines it runs");
        NO_MODEL.put("Model.id()", "its name");
        NO_MODEL.put("Model.capabilities()", "its traits");
        NO_MODEL.put("Model.is(Class)", "its traits");
        NO_MODEL.put("Model.as(Class)", "a cast");
    }

    static Yue2Provider provider(GateProbe p) { return p.subject(Yue2Provider.class); }

    static SongMaker maker(GateProbe p) { return provider(p).open(SET).as(SongMaker.class); }

    /**
     * A runtime over a model folder with YuE2's files in it as stand-ins, the model's header with the figures its sizing
     * reads, and a provider over it.
     */
    GateProbe probe() {
        try {
            Path root = Files.createTempDirectory(dir, "probe");
            for (var part : ModelCatalog.require(SET).parts()) {
                Path f = root.resolve("models").resolve(part.primary().file());
                Files.createDirectories(f.getParent());
                Files.write(f, part.role().equals("model") ? GgufHeaderTest.gguf("general.architecture", "yue2",
                        "yue2.config_json", CONFIG) : part.role().getBytes());
            }
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hf"))
                    .modelFolders(new ModelFolders(List.of(root.resolve("models")))).offline(true).token(null).build();
            SharedState shared = new SharedState();
            LocalRuntime runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
            Yue2Provider provider = new Yue2Provider(shared);
            return new GateProbe(runtime, provider, () -> {
                provider.close();
                shared.close();
            });
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test void everyEntryPointIsClassified() {
        Set<String> entries = new TreeSet<>(GateProbe.entryPoints(Yue2Provider.class, Songs.class, SongMaker.class, Model.class));
        entries.addAll(GateProbe.entryPoints(SongProvider.class));
        GateProbe.classified(entries, DRIVEN, NO_MODEL);
    }

    @Test void eachIsDecidedOnForItsCallerAndRefusedAsTheGateRefuses() {
        assertEquals(List.of(), GateProbe.drive(this::probe, DRIVEN));
    }
}
