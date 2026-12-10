package org.liberationdata.fornax.tts;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.api.Voice;
import org.liberationdata.fornax.hub.GgufHeaderTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** A speech model's voices from its mmproj's header, without loading it, and Kokoro's names read for language and gender. */
class VoicesTest {
    @TempDir Path dir;

    /** Kokoro-82M's voice pack, as ggml-org's mmproj-Kokoro-82M-F16.gguf names its tensors. */
    static final List<String> KOKORO = List.of("af_alloy", "af_aoede", "af_bella", "af_heart", "af_jessica", "af_kore",
            "af_nicole", "af_nova", "af_river", "af_sarah", "af_sky", "am_adam", "am_echo", "am_eric", "am_fenrir",
            "am_liam", "am_michael", "am_onyx", "am_puck", "am_santa", "bf_alice", "bf_emma", "bf_isabella", "bf_lily",
            "bm_daniel", "bm_fable", "bm_george", "bm_lewis", "ef_dora", "em_alex", "em_santa", "ff_siwis", "hf_alpha",
            "hf_beta", "hm_omega", "hm_psi", "if_sara", "im_nicola", "jf_alpha", "jf_gongitsune", "jf_nezumi",
            "jf_tebukuro", "jm_kumo", "pf_dora", "pm_alex", "pm_santa", "zf_xiaobei", "zf_xiaoni", "zf_xiaoxiao",
            "zf_xiaoyi", "zm_yunjian", "zm_yunxi", "zm_yunxia", "zm_yunyang");

    /** An mmproj's header: these voices' tensors among others, with this projector and default voice (null for none). */
    static byte[] mmproj(String projector, String defaultVoice, List<String> voices) {
        List<String> tensors = new ArrayList<>(List.of("a.gen.tok_embd.weight", "a.gen.out.weight"));
        voices.forEach(v -> tensors.add("voice." + v));
        Collections.shuffle(tensors, new Random(714));   // the table's order says nothing of the voices'
        List<Object> keys = new ArrayList<>(List.of("general.architecture", "clip", "clip.has_gen_audio_encoder", true));
        if (projector != null) keys.addAll(List.of(Voices.PROJECTOR, projector));
        if (defaultVoice != null) keys.addAll(List.of(Voices.DEFAULT_VOICE, defaultVoice));
        return GgufHeaderTest.gguf(tensors, keys.toArray());
    }

    List<Voice> read(byte[] header) throws IOException {
        return Voices.read(Files.write(dir.resolve("mmproj.gguf"), header));
    }

    /**
     * Kokoro's pack, read from its header alone: every voice, its default first and the rest in mtmd's order, each
     * with the language and gender its name says.
     */
    @Test void kokorosPackHasEachVoicesLanguageAndGender() throws Exception {
        List<Voice> voices = read(mmproj("kokoro", "af_heart", KOKORO));
        List<String> ids = voices.stream().map(Voice::id).toList();
        assertEquals(Stream.concat(Stream.of("af_heart"), KOKORO.stream().filter(v -> !v.equals("af_heart"))).toList(),
                ids, "the default first, the rest by name, as the loaded model lists them");
        assertEquals(new Voice("af_heart", "en-US", "female"), voices.getFirst());
        assertTrue(voices.contains(new Voice("am_michael", "en-US", "male")));
        assertTrue(voices.contains(new Voice("bf_emma", "en-GB", "female")));
        assertTrue(voices.contains(new Voice("bm_george", "en-GB", "male")));
        assertTrue(voices.contains(new Voice("ef_dora", "es-ES", "female")));
        assertTrue(voices.contains(new Voice("ff_siwis", "fr-FR", "female")));
        assertTrue(voices.contains(new Voice("hm_omega", "hi-IN", "male")));
        assertTrue(voices.contains(new Voice("im_nicola", "it-IT", "male")));
        assertTrue(voices.contains(new Voice("jf_alpha", "ja-JP", "female")));
        assertTrue(voices.contains(new Voice("pm_santa", "pt-BR", "male")));
        assertTrue(voices.contains(new Voice("zf_xiaobei", "zh-CN", "female")));
        assertTrue(voices.stream().allMatch(v -> v.language() != null && v.gender() != null), voices.toString());
    }

    /** A Kokoro name whose prefix isn't one of its languages and genders says neither: nulls, not a guess. */
    @Test void anUnknownPrefixSaysNeither() {
        for (String name : List.of("xf_new", "kf_new", "ax_new", "AF_heart", "af", "afheart", "a_f", "f", "af-heart"))
            assertEquals(new Voice(name, null, null), Voices.kokoro(name), name);
    }

    /** Another pack's voices are listed by name alone: their names aren't Kokoro's, and say nothing that is read. */
    @Test void anotherPacksVoicesAreNamesAlone() throws Exception {
        assertEquals(List.of(new Voice("M2", null, null), new Voice("F2", null, null)),
                read(mmproj("tiny_voca", "M2", List.of("F2", "M2"))));
        assertEquals(List.of(new Voice("af_x", null, null)), read(mmproj("zonos3_gen", null, List.of("af_x"))),
                "Kokoro's rule is Kokoro's alone");
        assertEquals(List.of(new Voice("alba", null, null), new Voice("marius", null, null)),
                read(mmproj("pockettts_gen", null, List.of("marius", "alba"))), "Pocket TTS's, one tensor each too");
    }

    /**
     * None for a model whose voices aren't known without loading it: one whose voices are the engine's own
     * (LFM3-Audio's), made of several tensors each (a cloning model's), or none at all (Soprano), or a header that
     * names no projector.
     */
    @Test void aModelWithNoVoicePackHasNone() throws Exception {
        assertEquals(List.of(), read(mmproj("lfm3a_gen", null, List.of())));
        assertEquals(List.of(), read(mmproj("chatterbox", null, List.of("default", "default.ref_spk"))));
        assertEquals(List.of(), read(mmproj("soprano", null, List.of())));
        assertEquals(List.of(), read(mmproj(null, null, List.of("af_heart"))));
        assertEquals(List.of(), read(mmproj("kokoro", "af_heart", List.of())), "a pack of none, its default not among them");
    }

    /** A tensor named just {@code voice.} has no voice name: not a voice. */
    @Test void aTensorWithoutAVoiceNameIsNotAVoice() throws Exception {
        assertEquals(List.of(new Voice("alba", null, null)), read(mmproj("tiny_voca", null, List.of("alba", ""))));
    }

    /** A default the pack hasn't isn't listed; the rest keep their order. */
    @Test void aDefaultNotInThePackIsNotListed() throws Exception {
        assertEquals(List.of("af_bella", "bm_george"),
                read(mmproj("kokoro", "af_heart", List.of("bm_george", "af_bella"))).stream().map(Voice::id).toList());
    }

    /**
     * The names in mtmd's order, by their UTF-8 bytes as its std::map keeps them, which isn't Java's UTF-16 order past
     * U+FFFF: an upper-case name before a lower-case one, and U+FF21 before an emoji.
     */
    @Test void theOrderIsByTheNamesBytes() throws Exception {
        String emoji = "😀", wide = "Ａ";
        assertTrue(emoji.compareTo(wide) < 0, "UTF-16 orders the emoji first");
        assertEquals(List.of("Zed", "alpha", wide, emoji),
                read(mmproj("tiny_voca", null, List.of(emoji, "alpha", wide, "Zed"))).stream().map(Voice::id).toList());
    }

    /** A file that isn't a GGUF, or a header cut short, can't be read: the listing then knows none. */
    @Test void aDamagedHeaderIsRefused() throws Exception {
        assertThrows(IOException.class, () -> read("not a gguf".getBytes()));
        byte[] whole = mmproj("kokoro", "af_heart", KOKORO);
        assertThrows(IOException.class, () -> read(java.util.Arrays.copyOf(whole, whole.length - 20)));
    }
}
