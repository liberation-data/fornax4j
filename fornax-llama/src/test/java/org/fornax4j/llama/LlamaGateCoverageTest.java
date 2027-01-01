package org.fornax4j.llama;

import org.fornax4j.Gate;
import org.fornax4j.GateProbe;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Chat;
import org.fornax4j.api.ChatRequest;
import org.fornax4j.api.DecideRequest;
import org.fornax4j.api.Decider;
import org.fornax4j.api.Embedder;
import org.fornax4j.api.ListenOptions;
import org.fornax4j.api.Message;
import org.fornax4j.api.Model;
import org.fornax4j.api.Reranker;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.UnsupportedCapabilityException;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.internal.LoadListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * fornax-llama's entry points under a {@link Gate} ({@link GateProbe}'s rule): every public method of its providers
 * ({@link LlamaProvider}, {@link SpeechRecognitionProvider}) and of the capability interfaces their models implement
 * ({@link Chat}, {@link Embedder}, {@link Reranker}, {@link Decider}, {@link Transcriber}), driven or listed; each driven
 * one decided on for its caller before its lease, and refused as the gate refuses it. No engine loads, and no library
 * is asked: templates and KV caches are stand-ins.
 */
class LlamaGateCoverageTest {
    @TempDir Path dir;

    /** As {@link LlamaProviderTest}: no GPU check for what a listing might read through the library. */
    private String allowCpu;

    @BeforeEach void allowCpu() { allowCpu = System.setProperty("fornax.allowCpu", "true"); }

    @AfterEach void restoreAllowCpu() {
        if (allowCpu == null) System.clearProperty("fornax.allowCpu");
        else System.setProperty("fornax.allowCpu", allowCpu);
    }

    /** What a probe drives: both providers, and the files they are asked for. */
    record Subject(LlamaProvider llama, SpeechRecognitionProvider asr, String chat, String embed, String rerank) {}

    static final Map<String, GateProbe.Entry> DRIVEN = new LinkedHashMap<>();
    static final Map<String, String> NO_MODEL = new LinkedHashMap<>();

    static Subject s(GateProbe p) { return p.subject(Subject.class); }

    static Chat chat(GateProbe p) { return s(p).llama().open(s(p).chat()).as(Chat.class); }

    static final float[] SECOND = new float[16000];

    static {
        Gate.Kind RUN = Gate.Kind.RUN;
        List<Message> hi = List.of(Message.user("hi"));
        DRIVEN.put("Chat.chat(List)", GateProbe.driven(p -> chat(p).chat(hi)));
        DRIVEN.put("Chat.chatAsync(List)", GateProbe.driven(p -> chat(p).chatAsync(hi)));
        DRIVEN.put("Chat.chat(ChatRequest,Consumer)", GateProbe.driven(p -> chat(p).chat(ChatRequest.of(hi), d -> {})));
        DRIVEN.put("Chat.chatAsync(ChatRequest,Consumer)", GateProbe.driven(p -> chat(p).chatAsync(ChatRequest.of(hi), d -> {})));
        DRIVEN.put("Embedder.embed(List)", GateProbe.driven(p -> s(p).llama().open(s(p).embed()).as(Embedder.class)
                .embed(List.of("hi")), RUN));
        DRIVEN.put("Reranker.rerank(String,List)", GateProbe.driven(p -> s(p).llama().open(s(p).rerank()).as(Reranker.class)
                .rerank("a kiln", List.of("a furnace")), RUN));
        DecideRequest decide = DecideRequest.of("Is it hot?", "a kiln", List.of("yes", "no"));
        DRIVEN.put("Decider.decide(DecideRequest)", GateProbe.driven(p -> chat(p).as(Decider.class).decide(decide)));
        DRIVEN.put("Decider.decide(List)", GateProbe.driven(p -> chat(p).as(Decider.class).decide(List.of(decide))));
        DRIVEN.put("LlamaProvider.chatJson(String,String,Consumer,Stopper,LoadListener)", GateProbe.driven(p -> s(p).llama()
                .chatJson(s(p).chat(), "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}", null,
                        new org.fornax4j.internal.Stopper(), LoadListener.NONE), RUN));
        DRIVEN.put("LlamaProvider.embed(String,List)", GateProbe.driven(p -> s(p).llama().embed(s(p).embed(), List.of("hi")), RUN));
        DRIVEN.put("LlamaProvider.rerank(String,String,List)", GateProbe.driven(p -> s(p).llama().rerank(s(p).rerank(), "a kiln",
                List.of("a furnace")), RUN));
        DRIVEN.put("LlamaProvider.decideJson(String,String)", GateProbe.driven(p -> s(p).llama().decideJson(s(p).chat(), "{}")));
        DRIVEN.put("Transcriber.transcribe(float[],int)", GateProbe.driven(p -> asr(p).transcribe(SECOND, 16000), RUN));
        DRIVEN.put("Transcriber.transcribe(float[],int,String)", GateProbe.driven(p -> asr(p).transcribe(SECOND, 16000, null), RUN));
        DRIVEN.put("Transcriber.transcribeAsync(float[],int,String,Consumer)",
                GateProbe.driven(p -> asr(p).transcribeAsync(SECOND, 16000, null, x -> {}), RUN));
        NO_MODEL.put("Transcriber.listen(ListenOptions,Consumer)", "refused here before anything is found: no live "
                + "transcription on llama.cpp's speech recognisers (listenIsRefusedBeforeAnythingIsFound; "
                + "fornax-whisper's is driven there)");
        for (String m : List.of("check(Found,boolean)", "checkTools(Found)", "checkTools(Found,String)", "checkDecide(Found)"))
            NO_MODEL.put("LlamaProvider." + m, "a check of a model its caller found, for a decision, before its call");
        NO_MODEL.put("LlamaProvider.templateTraits(Path)", "an engine hook, on a file read once INFO is decided on it");
        NO_MODEL.put("LlamaProvider.readsTemplates()", "whether it reads templates");
        NO_MODEL.put("Model.id()", "its name");
        NO_MODEL.put("Model.capabilities()", "its traits");
        NO_MODEL.put("Model.is(Class)", "its traits");
        NO_MODEL.put("Model.as(Class)", "a cast");
    }

    static Transcriber asr(GateProbe p) { return s(p).asr().open("qwen3-asr-0.6b").as(Transcriber.class); }

    /** A runtime over its own folder: a chat model, an embedding model and a reranker by path, and Qwen3-ASR's set. */
    GateProbe probe() {
        try {
            Path root = Files.createTempDirectory(dir, "probe");
            for (var part : ModelCatalog.require("qwen3-asr-0.6b").parts()) {
                Path f = root.resolve("models").resolve(part.primary().file());
                Files.createDirectories(f.getParent());
                Files.write(f, new byte[100]);
            }
            String chat = Files.write(root.resolve("plain-chat.gguf"), GgufHeaderTest.gguf("general.architecture", "qwen3",
                    "tokenizer.ggml.model", "gpt2")).toString();
            String embed = Files.write(root.resolve("embed.gguf"), GgufHeaderTest.gguf("general.architecture", "bert",
                    "bert.pooling_type", 2L)).toString();
            String rerank = Files.write(root.resolve("scorer.gguf"), GgufHeaderTest.gguf("general.architecture", "qwen3",
                    "qwen3.pooling_type", 4L)).toString();
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hf"))
                    .modelFolders(new ModelFolders(List.of(root.resolve("models")))).offline(true).token(null).build();
            SharedState shared = new SharedState();
            LocalRuntime runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
            var llama = new LlamaProvider(shared, (gguf, tokens) -> 1L, LlamaProviderTest.STAND_IN);
            var asr = new SpeechRecognitionProvider(shared, (gguf, tokens) -> 1L);
            return new GateProbe(runtime, new Subject(llama, asr, chat, embed, rerank), () -> {
                llama.close();
                asr.close();
                shared.close();
            });
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test void everyEntryPointIsClassified() {
        Set<String> entries = new TreeSet<>(GateProbe.entryPoints(LlamaProvider.class, Chat.class, Embedder.class,
                Reranker.class, Decider.class, Transcriber.class, Model.class));
        entries.addAll(GateProbe.entryPoints(SpeechRecognitionProvider.class));
        GateProbe.classified(entries, DRIVEN, NO_MODEL);
    }

    @Test void eachIsDecidedOnForItsCallerAndRefusedAsTheGateRefuses() {
        assertEquals(List.of(), GateProbe.drive(this::probe, DRIVEN));
    }

    /** A live transcription on Qwen3-ASR is refused as unsupported, with nothing decided on or leased. */
    @Test void listenIsRefusedBeforeAnythingIsFound() {
        try (GateProbe p = probe()) {
            assertThrows(UnsupportedCapabilityException.class, () -> asr(p).listen(ListenOptions.of(16000), e -> {}));
            assertEquals(List.of(), p.decisions);
            assertEquals(List.of(), p.leases);
        }
    }
}
