package org.liberationdata.fornax.tts;

import org.liberationdata.fornax.api.Voice;
import org.liberationdata.fornax.hub.GgufHeader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * What a speech model's files say of its voices ({@link Voice}): the one place their names are read for a language and
 * a gender, for a model loaded ({@link TtsModel#voiceDetails()}) and for one listed without loading it
 * ({@link TtsProvider}), so the two agree.
 *
 * <p>Without loading, the voices are read from the mmproj's header, where llama.cpp's mtmd finds them: a
 * {@code voice.<name>} tensor for each, for the projectors whose voices are that and nothing more ({@link #PACKS}), in
 * mtmd's order, its default ({@code clip.gen.audio.default_voice}) first and the rest by their names' bytes. Another
 * projector's voices (LFM3-Audio's two, named in the engine's code; a cloning model's, made of several tensors each)
 * aren't known until it is loaded, and none are listed for it.
 */
final class Voices {
    private Voices() {}

    /** The projector type of an mmproj's voice decoder, as its header names it. */
    static final String PROJECTOR = "clip.gen.audio.projector_type";
    /** The voice an mmproj speaks with when none is asked for, which mtmd lists first. */
    static final String DEFAULT_VOICE = "clip.gen.audio.default_voice";
    /** Kokoro's projector: its voices' names say their language and gender ({@link #kokoro}). */
    static final String KOKORO = "kokoro";
    /** The projectors whose voices mtmd takes one to a {@code voice.<name>} tensor (tools/mtmd/mtmd-model.cpp). */
    static final Set<String> PACKS = Set.of(KOKORO, "zonos3_gen", "tiny_voca", "pockettts_gen");

    /**
     * Kokoro's languages, by its voices' first letter: {@code af_heart} is American English, {@code bm_george} British
     * English, {@code jf_alpha} Japanese.
     */
    private static final Map<Character, String> KOKORO_LANGUAGES = Map.of('a', "en-US", 'b', "en-GB", 'e', "es-ES",
            'f', "fr-FR", 'h', "hi-IN", 'i', "it-IT", 'j', "ja-JP", 'p', "pt-BR", 'z', "zh-CN");

    /**
     * The voices of the model whose mmproj this is, as the loaded model would have them, without loading it: none for
     * a projector not among {@link #PACKS}, or a file that isn't a GGUF.
     *
     * @throws IOException if the header can't be read, or is cut short or damaged
     */
    static List<Voice> read(Path mmproj) throws IOException {
        GgufHeader.Contents h = GgufHeader.contents(mmproj);
        if (!(h.metadata().get(PROJECTOR) instanceof String projector) || !PACKS.contains(projector)) return List.of();
        // mtmd keeps them in a std::map: by their names' bytes, unsigned, which UTF-16's order isn't past U+FFFF
        TreeSet<String> names = new TreeSet<>(Comparator.comparing((String s) -> s.getBytes(StandardCharsets.UTF_8),
                Arrays::compareUnsigned));
        for (GgufHeader.Tensor t : h.tensors())
            if (t.name().startsWith("voice.") && t.name().length() > "voice.".length())
                names.add(t.name().substring("voice.".length()));
        List<String> ordered = new ArrayList<>(names.size());
        if (h.metadata().get(DEFAULT_VOICE) instanceof String d && names.remove(d)) ordered.add(d);
        ordered.addAll(names);
        return described(projector, ordered);
    }

    /** The voices by these names, in their order, as the model of this projector says them. */
    static List<Voice> described(String projector, List<String> names) {
        return names.stream().map(n -> KOKORO.equals(projector) ? kokoro(n) : new Voice(n, null, null)).toList();
    }

    /**
     * A Kokoro voice by its name: the first letter gives its language ({@link #KOKORO_LANGUAGES}) and the second its
     * gender ({@code f} female, {@code m} male), before an underscore ({@code af_heart}). A name that doesn't start so,
     * with a language and a gender both known, says neither: nulls, not a guess.
     */
    static Voice kokoro(String name) {
        String language = name.length() > 2 && name.charAt(2) == '_' ? KOKORO_LANGUAGES.get(name.charAt(0)) : null;
        String gender = language == null ? null : switch (name.charAt(1)) {
            case 'f' -> "female";
            case 'm' -> "male";
            default -> null;
        };
        return gender == null ? new Voice(name, null, null) : new Voice(name, language, gender);
    }
}
