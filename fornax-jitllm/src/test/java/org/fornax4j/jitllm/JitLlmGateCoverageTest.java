package org.fornax4j.jitllm;

import org.fornax4j.Gate;
import org.fornax4j.GateProbe;
import org.fornax4j.LocalModels;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Chat;
import org.fornax4j.api.ChatRequest;
import org.fornax4j.api.DecideRequest;
import org.fornax4j.api.Embedder;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Message;
import org.fornax4j.api.Model;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.internal.JsonChat;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Stopper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * fornax-jitllm's entry points under a {@link Gate} ({@link GateProbe}'s rule): every public method of
 * {@link JitLlmProvider}, of the server's {@link JsonChat} and of the capability interfaces its models implement
 * ({@link Chat}, {@link Embedder}), driven or listed; each driven one decided on for its caller before its lease, and
 * refused as the gate refuses it. No engine loads, and no TornadoVM is asked for.
 */
class JitLlmGateCoverageTest {
    @TempDir Path dir;

    /** What a probe drives: the provider, and the files it is asked for. */
    record Subject(JitLlmProvider provider, String chat, String embed) {}

    static final Map<String, GateProbe.Entry> DRIVEN = new LinkedHashMap<>();
    static final Map<String, String> NO_MODEL = new LinkedHashMap<>();

    static Subject s(GateProbe p) { return p.subject(Subject.class); }

    static Chat chat(GateProbe p) { return s(p).provider().open(s(p).chat()).as(Chat.class); }

    static Embedder embedder(GateProbe p) { return s(p).provider().open(s(p).embed()).as(Embedder.class); }

    static {
        Gate.Kind RUN = Gate.Kind.RUN;
        List<Message> hi = List.of(Message.user("hi"));
        DRIVEN.put("Chat.chat(List)", GateProbe.driven(p -> chat(p).chat(hi), RUN));
        DRIVEN.put("Chat.chatAsync(List)", GateProbe.driven(p -> chat(p).chatAsync(hi), RUN));
        DRIVEN.put("Chat.chat(ChatRequest,Consumer)", GateProbe.driven(p -> chat(p).chat(ChatRequest.of(hi), d -> {}), RUN));
        DRIVEN.put("Chat.chatAsync(ChatRequest,Consumer)",
                GateProbe.driven(p -> chat(p).chatAsync(ChatRequest.of(hi), d -> {}), RUN));
        DRIVEN.put("Embedder.embed(List)", GateProbe.driven(p -> embedder(p).embed(List.of("hi")), RUN));
        String request = "{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}";
        for (String on : List.of("JitLlmProvider", "JsonChat")) {
            DRIVEN.put(on + ".chatJson(String,String,Consumer,Stopper,LoadListener)", GateProbe.driven(p -> s(p).provider()
                    .chatJson(s(p).chat(), request, null, new Stopper(), LoadListener.NONE), RUN));
            DRIVEN.put(on + ".embed(String,List)", GateProbe.driven(p -> s(p).provider().embed(s(p).embed(), List.of("hi")), RUN));
            NO_MODEL.put(on + ".check(Found,boolean)", "a check of a model its caller found, for a decision, before its call");
        }
        for (String m : List.of("checkTools(Found)", "checkTools(Found,String)", "checkDecide(Found)"))
            NO_MODEL.put("JsonChat." + m, "a check of a model its caller found, for a decision, before its call");
        NO_MODEL.put("JsonChat.templateTraits(Path)", "none: jitllm reads no templates");
        NO_MODEL.put("JsonChat.readsTemplates()", "whether it reads templates: it doesn't");
        for (String m : List.of("rerank(String,String,List)", "ranking(String,String,List)", "decideJson(String,String)",
                "decisions(String,List)"))
            NO_MODEL.put("JsonChat." + m, "refused before anything is found: jitllm neither reranks nor decides "
                    + "(theOthersAreRefusedBeforeAnythingIsFound)");
        NO_MODEL.put("Model.id()", "its name");
        NO_MODEL.put("Model.capabilities()", "its traits");
        NO_MODEL.put("Model.is(Class)", "its traits");
        NO_MODEL.put("Model.as(Class)", "a cast");
    }

    /**
     * A runtime with one slot a model, as jitllm takes, over its own folder: a chat model and an embedding model by path.
     */
    GateProbe probe() {
        try {
            Path root = Files.createTempDirectory(dir, "probe");
            String chat = Files.write(root.resolve("plain-chat.gguf"), GgufHeaderTest.gguf("general.architecture", "qwen3",
                    "tokenizer.ggml.model", "gpt2")).toString();
            String embed = Files.write(root.resolve("embed.gguf"), GgufHeaderTest.gguf("general.architecture", "qwen3",
                    "qwen3.pooling_type", 3L)).toString();
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hf")).modelFolders(ModelFolders.none()).offline(true)
                    .token(null).build();
            var d = LocalRuntime.Settings.defaults(hub);
            SharedState shared = new SharedState();
            LocalRuntime runtime = new LocalRuntime(new LocalRuntime.Settings(hub, d.budgetBytes(), d.idleTimeout(), 2048, 1,
                    List.of(), true, d.embeddings(), d.embeddingSha256(), LocalModels.Wording.IN_PROCESS, d.pulls(), d.log()));
            shared.put(LocalRuntime.class, runtime);
            var provider = (JitLlmProvider) new JitLlmProvider.Factory().create(FornaxConfig.local(), shared);
            return new GateProbe(runtime, new Subject(provider, chat, embed), () -> {
                provider.close();
                shared.close();
            });
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test void everyEntryPointIsClassified() {
        GateProbe.classified(GateProbe.entryPoints(JitLlmProvider.class, JsonChat.class, Chat.class, Embedder.class,
                Model.class), DRIVEN, NO_MODEL);
    }

    @Test void eachIsDecidedOnForItsCallerAndRefusedAsTheGateRefuses() {
        assertEquals(List.of(), GateProbe.drive(this::probe, DRIVEN));
    }

    /** Reranking and deciding are refused as unsupported, with nothing decided on or leased. */
    @Test void theOthersAreRefusedBeforeAnythingIsFound() {
        try (GateProbe p = probe()) {
            JitLlmProvider provider = s(p).provider();
            assertThrows(UnsupportedOperationException.class, () -> provider.rerank(s(p).chat(), "a kiln", List.of("a furnace")));
            assertThrows(UnsupportedOperationException.class, () -> provider.ranking(s(p).chat(), "a kiln", List.of("a furnace")));
            assertThrows(UnsupportedOperationException.class, () -> provider.decideJson(s(p).chat(), "{}"));
            assertThrows(UnsupportedOperationException.class, () -> provider.decisions(s(p).chat(),
                    List.of(DecideRequest.of("Is it hot?", "a kiln", List.of("yes", "no")))));
            assertEquals(List.of(), p.decisions);
            assertEquals(List.of(), p.leases);
        }
    }
}
