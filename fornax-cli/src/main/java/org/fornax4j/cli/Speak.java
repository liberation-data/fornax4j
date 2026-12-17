package org.fornax4j.cli;

import org.fornax4j.cli.Args.UsageException;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.api.SpeedMethod;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.tts.SpeechGeneration;
import org.fornax4j.tts.TtsModel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** {@code fornax speak}: text to a WAV with a text-to-speech model (llama.cpp's TTS). */
final class Speak {
    static final Set<String> OPTIONS = Set.of("model", "voice", "out", "mmproj", "speed");
    static final Set<String> FLAGS = Set.of("list-voices", Fit.FLAG);
    static final String MODEL = "kokoro";

    static final String USAGE = """
            usage: fornax speak ["text"] [options]

            Speaks the text and writes it as a WAV. Without text, reads it from stdin. The model is pulled
            first if it isn't downloaded yet.

              --model M            a speech alias (default kokoro), or a GGUF by org/name:file.gguf or path, with --mmproj
              --mmproj M           the model's mmproj (its voices and audio decoder), by org/name:file.gguf or path
              --voice V            default the model's own first voice (Kokoro's af_heart); --list-voices for the others
              --list-voices        print the model's voices and stop
              --speed S            from 0.25 to 4 times its pace (default 1): Kokoro paces itself; other models are
                                   stretched, keeping their pitch
              --out FILE           where to write it (default speech.wav here, numbered rather than overwrite one;
                                   a folder, or a name ending in /, puts speech.wav in it)
              --force              load it even if it looks too big for the memory there is""";

    static int run(Args a, FornaxHub hub, BufferedReader in, PrintStream out, PrintStream err) throws IOException {
        boolean list = a.has("list-voices");
        String text = String.join(" ", a.positional()).strip();
        if (list && !text.isEmpty()) throw new UsageException("--list-voices takes no text");
        if (!list && text.isEmpty()) {
            if (Main.terminal()) throw new UsageException("what should it say? Give the text, or pipe it on stdin");
            text = Chat.readAll(in);
            if (text.isBlank()) throw new UsageException("no text (give it, or pipe it on stdin)");
        }
        float speed = a.floatOption("speed", 1);
        if (speed == 0 || !(speed >= Requests.MIN_SPEED && speed <= Requests.MAX_SPEED))
            throw new UsageException("--speed must be from 0.25 to 4, not " + a.option("speed", ""));
        Path file = list ? null : OutFile.choose(a.option("out", null), Path.of(""), "speech.wav", ".wav");
        String spec = a.option("model", MODEL), mmprojSpec = a.option("mmproj", null);
        if (mmprojSpec == null && Models.withoutMmproj(spec))
            throw new UsageException(spec + " needs its mmproj (its voices and audio decoder): --mmproj org/name:mmproj-file.gguf or a path");
        var m = Models.fetch(spec, Kind.SPEECH, "speak", true, hub, err, Main.terminal());
        Path mmproj = mmprojSpec != null ? Models.fetch(mmprojSpec, Kind.SPEECH, "speak --mmproj", true, hub, err, Main.terminal()).file("gguf")
                : m.file("mmproj");

        Fit.tts(a, m.file("gguf"), mmproj, err);
        err.println("[fornax] loading " + Fmt.name(m.name()));
        long t0 = System.nanoTime();
        try (var tts = new TtsModel(m.file("gguf").toString(), mmproj.toString())) {
            err.printf("[fornax] loaded in %s%n", Fmt.seconds(secs(t0)));
            if (list) {
                list(tts.voices(), m.name(), out, err);
                return 0;
            }
            String voice = voice(a.option("voice", null), tts.voices(), m.name());
            long g0 = System.nanoTime();
            var spoken = SpeechGeneration.speak(tts, text, voice, speed);
            var audio = spoken.audio();
            double s = secs(g0);
            audio.writeWav(file.toFile());
            err.println(Main.style.done(String.format(Locale.ROOT, "[fornax] %s of audio in %s (%.1fx real time)%s%s", Fmt.seconds(audio.seconds()), Fmt.seconds(s),
                    audio.seconds() / s, voice == null ? "" : ", voice " + Fmt.name(voice), speedNote(speed, spoken.method()))));
        }
        out.println(file);
        return 0;
    }

    /** {@code --list-voices}: a voice a line. */
    static void list(List<String> voices, String name, PrintStream out, PrintStream err) {
        if (voices.isEmpty()) err.println("[fornax] " + Fmt.name(name) + " has no predefined voices");
        voices.forEach(v -> out.println(Fmt.name(v)));
    }

    /** The voice asked for, which the model must have, else its default (the first), or null for a model with none. */
    static String voice(String asked, List<String> voices, String name) {
        if (asked == null) return voices.isEmpty() ? null : voices.get(0);
        if (!voices.isEmpty() && !voices.contains(asked))
            throw new Main.Failure(name + " has no voice " + asked + "; its voices: " + String.join(" ", voices.stream().map(Fmt::name).toList()));
        return asked;
    }

    /** How the speed was made, for the done line: nothing at the model's own pace. */
    static String speedNote(float speed, SpeedMethod method) {
        return method == SpeedMethod.OWN ? "" : String.format(Locale.ROOT, ", speed %s (%s)", String.valueOf(speed),
                method == SpeedMethod.NATIVE ? "the model's own pacing" : "stretched");
    }

    private static double secs(long t) { return (System.nanoTime() - t) / 1e9; }
}
