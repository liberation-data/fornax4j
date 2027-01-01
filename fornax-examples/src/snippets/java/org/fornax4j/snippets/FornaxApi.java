package org.fornax4j.snippets;

// --8<-- [start:open]
import org.fornax4j.api.Chat;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.Message;
import org.fornax4j.api.Reply;

import java.util.List;
// --8<-- [end:open]
// --8<-- [start:stream]
import org.fornax4j.api.ChatRequest;
// --8<-- [end:stream]
// --8<-- [start:tools]
import org.fornax4j.api.Tool;
import org.fornax4j.api.ToolCall;

import java.util.ArrayList;
// --8<-- [end:tools]
// --8<-- [start:image]
import org.fornax4j.api.Image;

import java.nio.file.Files;
import java.nio.file.Path;
// --8<-- [end:image]
import org.fornax4j.api.ImageRequest;
// --8<-- [start:others]
import org.fornax4j.api.Ranking;
import org.fornax4j.api.Song;
import org.fornax4j.api.SongRequest;
import org.fornax4j.api.Stems;
import org.fornax4j.api.Track;
// --8<-- [end:others]
// --8<-- [start:decide]
import org.fornax4j.api.DecideRequest;
import org.fornax4j.api.Decider;
import org.fornax4j.api.Decision;
// --8<-- [end:decide]
// --8<-- [start:detect]
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Detections;
// --8<-- [end:detect]
// --8<-- [start:models]
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.NoRoomException;
// --8<-- [end:models]
// --8<-- [start:download]
import org.fornax4j.api.Download;
import org.fornax4j.api.NoDiskSpaceException;
// --8<-- [end:download]
// --8<-- [start:importModel]
import org.fornax4j.api.ModelImport;
// --8<-- [end:importModel]
// --8<-- [start:timeouts]
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.ServerUnreachableException;

import java.net.URI;
import java.time.Duration;
// --8<-- [end:timeouts]
// --8<-- [start:shared]
import org.fornax4j.api.Fornax;
import org.fornax4j.api.SharedServer;
import org.fornax4j.api.SharedServerException;

import java.nio.file.Path;
import java.time.Duration;
// --8<-- [end:shared]
// --8<-- [start:shared-connect]
import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.api.SharedServer;

import java.net.URI;
// --8<-- [end:shared-connect]
// --8<-- [start:after-update]
import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.api.SharedServer;
import org.fornax4j.api.SharedServer.StopResult;
import org.fornax4j.api.Version;

import java.time.Duration;
// --8<-- [end:after-update]

/** The snippets of website/src/content/docs/docs/guides/fornax-api.md: compiled, never run. */
class FornaxApi {
    void open() {
        // --8<-- [start:open]
        try (Fornax fornax = Fornax.open()) {   // in-process, or on the Fornax4j Server that fornax.server names
            Chat chat = fornax.chat("qwen3-4b");
            Reply r = chat.chat(List.of(Message.user("Why is the sky blue? One sentence.")));
            System.out.println(r.text());
        }
        // --8<-- [end:open]
    }

    void stream(Chat chat) {
        // --8<-- [start:stream]
        var request = ChatRequest.of(List.of(Message.user("Write a haiku about a kiln.")))
                .withThinking(false).withTemperature(0.7).withMaxTokens(256);
        Reply r = chat.chat(request, piece -> {
            if (!piece.reasoning()) System.out.print(piece.text());   // the answer as it comes; the reasoning apart
        });
        System.out.printf("%n%.1f tokens/s, first token after %d ms%n", r.tokensPerSecond(), r.firstToken().toMillis());
        // --8<-- [end:stream]
    }

    void load(Chat chat) {
        // --8<-- [start:load]
        Reply r = chat.chat(ChatRequest.of(List.of(Message.user("Hello"))), d -> {
            switch (d.kind()) {
                case LOADING -> System.out.println("loading the model...");
                case LOADED -> System.out.printf("loaded in %.1f s%n", d.load().toMillis() / 1000.0);
                case REASONING -> {}                     // the model thinking, shown apart or not at all
                case TEXT -> System.out.print(d.text());
                case TOOL_CALL -> {}                     // a tool call taking shape: d.call() so far
            }
        });
        // r.load() is the wait for the model (zero once it is loaded); firstToken() and tokensPerSecond() start after it
        // --8<-- [end:load]
    }

    void cancel(Chat chat) {
        // --8<-- [start:cancel]
        var reply = chat.chatAsync(ChatRequest.of(List.of(Message.user("Tell me a long story."))), piece -> {});
        reply.cancel(true);   // in-process the engine stops; on a server the request is hung up, and it stops there
        // --8<-- [end:cancel]
    }

    void tools(Chat chat) {
        // --8<-- [start:tools]
        var weather = new Tool("get_weather", "The weather in a city now", """
                {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]}""");
        List<Message> conversation = new ArrayList<>(List.of(Message.user("What's the weather in Nashville?")));
        var request = ChatRequest.of(conversation).withTools(List.of(weather)).withTemperature(0);

        Reply reply = chat.chat(request, piece -> {});
        while (!reply.toolCalls().isEmpty()) {
            conversation.add(reply.message());                        // the model's turn, with its calls
            for (ToolCall call : reply.toolCalls()) {
                String result = call.name().equals("get_weather")     // call.arguments() is the model's JSON
                        ? "{\"temp_c\": 24, \"sky\": \"clear\"}" : "{\"error\": \"unknown tool\"}";
                conversation.add(Message.tool(call.id(), result));
            }
            reply = chat.chat(request.withMessages(conversation), piece -> {});
        }
        System.out.println(reply.text());
        // --8<-- [end:tools]
    }

    void schema(Chat chat) {
        // --8<-- [start:schema]
        var request = ChatRequest.of(List.of(Message.user("Invent a country song: its title and tempo.")))
                .withResponseSchema("""
                        {"type": "object", "properties": {"title": {"type": "string"}, "bpm": {"type": "integer"}},
                         "required": ["title", "bpm"]}""");
        String json = chat.chat(request, piece -> {}).text();   // JSON that follows the schema
        // --8<-- [end:schema]
    }

    void image(Fornax fornax) throws Exception {
        // --8<-- [start:image]
        Image invoice = Image.of(Files.readAllBytes(Path.of("invoice.png")));
        var request = ChatRequest.of(List.of(Message.user("What is the total?", List.of(invoice))));
        System.out.println(fornax.chat("qwen3-vl-4b").chat(request, piece -> {}).text());
        // --8<-- [end:image]
    }

    void others(Fornax fornax) throws Exception {
        // --8<-- [start:others]
        Ranking ranking = fornax.reranker("ggml-org/Qwen3-Reranker-0.6B-Q8_0-GGUF:qwen3-reranker-0.6b-q8_0.gguf")
                .rerank("Which glaze is food-safe?", List.of("Raw lead glazes leach.", "Celadon over stoneware is fine."));
        int best = ranking.scores().getFirst().index();          // the document that answers it best

        Image photo = Image.of(Files.readAllBytes(Path.of("vase.png")));
        Image blue = fornax.imageEditor("flux2-klein").edit("make the vase cobalt blue", photo);
        Files.write(Path.of("vase-blue.png"), blue.png());

        Song song = fornax.songMaker("ace-step-turbo").songAsync(SongRequest.of("lo-fi piano, rain").withSeconds(60)).get();
        Files.write(Path.of("song.wav"), song.track().wav());   // song.seed() makes it again

        Stems stems = fornax.stemSeparator("thepatch/htdemucs-GGUF:htdemucs-42M-v1.0-F32.gguf")
                .separate(Track.of(Files.readAllBytes(Path.of("song.wav"))));
        Files.write(Path.of("vocals.wav"), stems.get("vocals").wav());
        // --8<-- [end:others]
        System.out.println(best);   // --8<-- [skip]
    }

    void detect(Fornax fornax) throws Exception {
        // --8<-- [start:detect]
        byte[] photo = Files.readAllBytes(Path.of("aerial.jpg"));   // a PNG or JPEG
        Detections found = fornax.detector("grounding-dino-tiny")
                .detect(DetectRequest.of(photo, List.of("roof", "swimming pool")).withThreshold(0.35f));
        for (Detections.Detection d : found.detections()) {          // best first, in the photo's pixels
            System.out.printf("%s %.2f [%.0f, %.0f, %.0f, %.0f]%n", d.label(), d.score(), d.x0(), d.y0(), d.x1(), d.y1());
        }
        // --8<-- [end:detect]
        // --8<-- [start:detect-florence]
        Detections things = fornax.detector("florence-2-base").detect(photo);   // no labels: it names what it finds
        for (Detections.Detection d : things.detections()) {         // as it wrote them; d.score() is null
            System.out.printf("%s [%.0f, %.0f, %.0f, %.0f]%n", d.label(), d.x0(), d.y0(), d.x1(), d.y1());
        }
        // --8<-- [end:detect-florence]
    }

    void decide(Fornax fornax) {
        // --8<-- [start:decide]
        Decider decider = fornax.decider("qwen3-4b");
        List<String> kinds = List.of("bug", "feature", "question");
        Decision d = decider.decide(DecideRequest.of("Classify the issue by its kind.", "The app crashes on save.", kinds));
        System.out.println(d.best().label() + " " + d.best().probability() + " coverage " + d.coverage());

        // many inputs against one instruction: one engine call, which reads the instruction once
        List<Decision> all = decider.decide(List.of(
                DecideRequest.of("Classify the issue by its kind.", "Please add a dark mode.", kinds),
                DecideRequest.of("Classify the issue by its kind.", "How do I export?", kinds)));
        // --8<-- [end:decide]
        System.out.println(all);   // --8<-- [skip]
    }

    void models(Fornax fornax) {
        // --8<-- [start:models]
        try {
            fornax.load("qwen3-4b");                 // ahead of the first call; idle models are unloaded to make room
        } catch (NoRoomException e) {
            System.out.println(e.getMessage());      // what it needs, what is free, and which models hold the rest
            for (var h : e.holders()) System.out.println("held by " + h.id() + (h.pinned() ? " (pinned)" : ""));
        }
        fornax.pin("qwen3-embedding-0.6b");          // kept loaded until it is unpinned or unloaded
        for (ModelInfo m : fornax.models())
            System.out.printf("%s: %s, %d MB%s%n", m.id(), m.state(), m.residentBytes() >> 20, m.pinned() ? ", pinned" : "");
        long spare = 8L << 30;                       // what the app can give a model
        for (ModelInfo m : fornax.models())          // what a load would take, known before it: -1 if not all on disk
            if (m.state() == ModelInfo.State.NOT_LOADED && m.sizeBytes() > spare) System.out.println(m.id() + " won't fit");
        fornax.unload("qwen3-4b");                   // once its running calls are done; unpins it too
        // --8<-- [end:models]
    }

    void download(Fornax fornax) throws Exception {
        // --8<-- [start:download]
        try {
            Download d = fornax.download("qwen3-4b", p ->   // on the server's disk with fornax.server, else this one's
                    System.out.printf("%s: %.0f%%%n", p.id(), p.fraction() * 100));
            ModelInfo m = d.result().get();          // on disk now, not loaded; d.cancel() stops it and deletes its parts
            System.out.println(m.id() + " is " + m.state());
        } catch (NoDiskSpaceException e) {
            System.out.println(e.getMessage());      // what it needs, and what is free
        }
        // --8<-- [end:download]
    }

    void importModel(Fornax fornax) {
        // --8<-- [start:importModel]
        ModelImport m = fornax.importModel("all-minilm-l6-v2", Path.of("/opt/some-app/models/all-MiniLM-L6-v2.Q8_0.gguf"));
        switch (m.outcome()) {
            case WRITTEN, PRESENT -> System.out.println(m.id() + " is in the cache");   // m.inCache()
            case WRONG, OTHER -> System.out.println(m.message());   // something else in its place, left as it is
        }
        // --8<-- [end:importModel]
    }

    void timeouts() {
        // --8<-- [start:timeouts]
        var config = FornaxConfig.builder().server(URI.create("https://gpu-box:8080"))
                .connectTimeout(Duration.ofSeconds(5))   // to connect (10 s by default)
                .requestTimeout(Duration.ofMinutes(1))   // for a reply to begin (an hour by default)
                .readTimeout(Duration.ofSeconds(30))     // between a begun reply's bytes, a stream's (5 minutes)
                .build();
        try (Fornax fornax = Fornax.open(config)) {
            System.out.println(fornax.models().size() + " models");
        } catch (ServerUnreachableException e) {
            System.out.println(e.getMessage());          // which bound ran out, and the setting for it
        }
        // --8<-- [end:timeouts]
    }

    void shared() {
        // --8<-- [start:shared]
        var options = SharedServer.Options.builder()
                .serverCommand(Path.of("/opt/my-app/fornax/bin/fornax"))   // the app's bundled one, if none is installed
                .timeout(Duration.ofSeconds(60))                           // to start one (30 s by default)
                .onRejoin(s -> System.out.println("joined it again, pid " + s.pid()))   // after a restart
                .client("org.example.my-app", "My App")                  // registered, and named on each request
                .build();
        try (Fornax fornax = Fornax.shared(options)) {                     // found, or started and waited for
            System.out.println(fornax.models().size() + " models");
        } catch (SharedServerException.IncompatibleServer e) {
            System.out.println("running " + e.found() + ", not one of " + e.wanted());
        } catch (SharedServerException e) {
            System.out.println(e.getMessage());   // not installed, failed to start, or still starting
        }
        // --8<-- [end:shared]
    }

    void sharedConnect() {
        // --8<-- [start:shared-connect]
        RunningServer server = SharedServer.connect();
        URI base = server.openAiBase();          // http://127.0.0.1:54154/v1, for any OpenAI client...
        String key = server.token().reveal();    // ...with this as its API key
        // --8<-- [end:shared-connect]
        System.out.println(base + " " + key.length());
    }

    void afterUpdate(SharedServer.Options options) {
        // --8<-- [start:after-update]
        RunningServer running = SharedServer.connect(options);
        String installed = SharedServer.installed(options).map(SharedServer.Installed::version).orElse(null);
        if (installed != null && options.range().contains(installed)   // what a restart would run, and connect takes
                && !Version.parse(installed).equals(Version.parse(running.version()))) {
            System.out.println(installed + " is installed, " + running.version() + " is running");
            // the person says yes to a restart:
            StopResult r = SharedServer.stop(options, SharedServer.Stop.whenIdle(Duration.ofMinutes(30)));
            switch (r.outcome()) {
                case STOPPED, NOT_RUNNING -> SharedServer.connect(options);   // starts the installed version
                case CANNOT_STOP_WHEN_IDLE -> System.out.println("offer to restart it now");   // Stop.now()
                case PREDATES_STOP -> System.out.println("stop it with kill " + r.pid());   // from before stop
                case COULD_NOT_STOP -> System.out.println(r.reason());
            }
        }
        // --8<-- [end:after-update]
    }

    void imageProgress(Fornax fornax) {
        // --8<-- [start:image-progress]
        List<Image> images = fornax.imageMaker("flux2-klein")
                .generateAsync(ImageRequest.of("a fornax at dusk").withN(4).withSteps(4), p ->
                        System.out.printf("%.0f%% %s%n", p.fraction() * 100, p.message()))   // 31% Image 2 of 4, step 1 of 4
                .join();
        // --8<-- [end:image-progress]
    }
}
