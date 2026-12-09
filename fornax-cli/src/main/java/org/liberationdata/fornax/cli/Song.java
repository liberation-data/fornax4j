package org.liberationdata.fornax.cli;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.acestep.AceStepModel;
import org.liberationdata.fornax.acestep.AceStepProvider;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.cli.Args.UsageException;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.yue2.Yue2Model;
import org.liberationdata.fornax.yue2.Yue2Provider;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/** {@code fornax song}: a song from a description (and lyrics), with ACE-Step (acestep.cpp) or YuE2 (yue2.cpp). */
final class Song {
    static final Set<String> FLAGS = Set.of(Fit.FLAG);
    static final Set<String> OPTIONS = Set.of("lyrics", "seconds", "seed", "out");

    static final String USAGE = """
            usage: fornax song <model> "description" [options]

            Makes a song from a description of its style (genre, instruments, voice, mood) and writes it as a WAV.
            <model> is a song alias: %s.
            A model that isn't downloaded yet is pulled first.
            YuE2's weights are CC BY-NC 4.0: no commercial use of them or of what they make.

            Without --lyrics, ace-step and ace-step-xl (with the 4B lyric LM) and yue2 write their own words;
            ace-step-turbo and ace-step-xl-turbo make an instrumental.

              --lyrics FILE        the words to sing, with section tags such as [Verse] and [Chorus]; - reads stdin;
                                   [Instrumental] makes an instrumental
              --seconds N          length (default 30, at most 600)
              --seed N             default random; the seed is printed, to make the same song again
              --out FILE           where to write it (default song.wav here, numbered rather than overwrite one;
                                   a folder, or a name ending in /, puts song.wav in it)
              --force              load it even if it looks too big for the memory there is""".formatted(Models.ids(Kind.SONG));

    /** A loaded song model: the one call song and test make of ACE-Step and YuE2 alike. */
    interface Singer extends AutoCloseable {
        Audio sing(String requestJson);
        @Override void close();
    }

    static int run(Args a, FornaxHub hub, BufferedReader in, PrintStream out, PrintStream err) throws IOException {
        String spec = a.positional(0);
        if (spec == null) throw new UsageException("which model? " + Models.kinds(Kind.SONG));
        String description = String.join(" ", a.rest(1)).strip();
        if (description.isEmpty()) throw new UsageException("what kind of song? Describe it: genre, instruments, voice, mood");
        String lyricsFile = a.option("lyrics", null);
        String lyrics = lyricsFile == null ? null : lyricsFile.equals("-") ? Chat.readAll(in) : read(Path.of(lyricsFile));
        int seconds = a.intOption("seconds", 30);
        if (seconds < 1) throw new UsageException("--seconds must be at least 1");
        long seed = a.intOption("seed", ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE));
        Path file = OutFile.choose(a.option("out", null), Path.of(""), "song.wav", ".wav");
        // The request before anything downloads or loads, so one its engine's check refuses (request) is said first.
        // Only a song set's alias gets this far: fetch refuses any other spec, as before.
        var named = ModelCatalog.byName(spec).filter(s -> s.kind() == Kind.SONG);
        String request = named.isEmpty() ? null : request(named.get(), description, lyrics, seconds, seed);
        var m = Models.fetch(spec, Kind.SONG, "song", false, hub, err, Main.terminal());
        if (request == null) request = request(m.set(), description, lyrics, seconds, seed);

        Fit.set(a, m.set(), m.files().values(), err);
        err.println("[fornax] loading " + m.set().id() + ": " + m.set().title());
        long t0 = System.nanoTime();
        try (var model = load(m.set(), m.files())) {
            err.printf("[fornax] loaded in %s%n", Fmt.seconds(secs(t0)));
            long g0 = System.nanoTime();
            Audio audio = model.sing(request);
            audio.writeWav(file.toFile());
            err.printf("[fornax] %s of audio in %s, seed %d%n", Fmt.seconds(audio.seconds()), Fmt.seconds(secs(g0)), seed);
        }
        out.println(file);
        return 0;
    }

    /**
     * The engine's request JSON: acestep.cpp's or yue2.cpp's, as Fornax4j Server sends it, with each set's own steps.
     * lyrics null: the set writes its own if it has a lyric LM (an ACE-Step set with an {@code lm}, or YuE2), else an
     * instrumental. It is the one its engine's check ({@link AceStepModel#checked} or {@link Yue2Model#checked})
     * returns, so that this refuses what that refuses. An ACE-Step description over {@link AceStepModel#MAX_CAPTION} is
     * refused here first only to name it as the user gave it (checked would say caption). A YuE2 song over
     * {@link Requests#MAX_SONG_SECONDS} is refused here too, as ACE-Step's check refuses one: yue2.cpp takes longer, but
     * Fornax4j makes at most that (#587).
     *
     * @throws IllegalArgumentException for a request {@link AceStepModel#checked} or {@link Yue2Model#checked} refuses
     */
    static String request(ModelSet m, String description, String lyrics, int seconds, long seed) {
        if (!m.engine().equals("acestep.cpp")) {
            if (seconds > Requests.MAX_SONG_SECONDS)
                throw new IllegalArgumentException("duration must be at most " + Requests.MAX_SONG_SECONDS + " seconds");
            return Yue2Model.checked(Yue2Provider.request(description, lyrics, seconds, seed, null));
        }
        if (description.length() > AceStepModel.MAX_CAPTION)
            throw new IllegalArgumentException("the description can be at most " + AceStepModel.MAX_CAPTION + " characters, not "
                    + description.length());
        return AceStepModel.checked(AceStepProvider.request(m, description, lyrics, seconds, seed, null));
    }

    /** The set's engine, loaded and kept loaded. */
    static Singer load(ModelSet m, Map<String, Path> files) {
        if (m.engine().equals("acestep.cpp")) {
            Path lm = files.get("lm");   // the turbo sets without the lyric LM: caption and lyrics drive the DiT directly
            var model = new AceStepModel(lm == null ? null : lm.toString(), files.get("text_encoder").toString(),
                    files.get("dit").toString(), files.get("vae").toString(), true);
            return new Singer() {
                @Override public Audio sing(String json) { return model.generate(json).audio(); }
                @Override public void close() { model.close(); }
            };
        }
        var model = new Yue2Model(files.get("model").toString(), files.get("vae").toString(), true, 0);
        return new Singer() {
            @Override public Audio sing(String json) { return model.generate(json).audio(); }
            @Override public void close() { model.close(); }
        };
    }

    private static String read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) throw new Main.Failure("no such lyrics file: " + file);
        return Files.readString(file).strip();
    }

    private static double secs(long t) { return (System.nanoTime() - t) / 1e9; }
}
