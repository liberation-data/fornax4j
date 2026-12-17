package org.fornax4j.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

public class GgufHeaderTest {
    @TempDir Path dir;

    /** A GGUF header (no tensors) with the given metadata, as llama.cpp's gguf writer lays it out. */
    public static byte[] gguf(Object... keysAndValues) { return gguf(List.of(), keysAndValues); }

    /**
     * A GGUF header with the given metadata and a table of these tensors (each one F32 number, 32 bytes apart), as
     * llama.cpp's gguf writer lays it out; without their data, which no header reader reads.
     */
    public static byte[] gguf(List<String> tensors, Object... keysAndValues) {
        var out = new ByteArrayOutputStream();
        out.writeBytes("GGUF".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(le(4).putInt(3).array());
        out.writeBytes(le(8).putLong(tensors.size()).array());
        out.writeBytes(le(8).putLong(keysAndValues.length / 2).array());
        for (int i = 0; i < keysAndValues.length; i += 2) {
            string(out, (String) keysAndValues[i]);
            switch (keysAndValues[i + 1]) {
                case Boolean b -> { out.writeBytes(le(4).putInt(7).array()); out.write(b ? 1 : 0); }
                case String s -> { out.writeBytes(le(4).putInt(8).array()); string(out, s); }
                case Integer n -> { out.writeBytes(le(4).putInt(5).array()); out.writeBytes(le(4).putInt(n).array()); }
                case Long n -> { out.writeBytes(le(4).putInt(4).array()); out.writeBytes(le(4).putInt(n.intValue()).array()); }   // a uint32
                case Float f -> { out.writeBytes(le(4).putInt(6).array()); out.writeBytes(le(4).putFloat(f).array()); }
                case String[] a -> {   // an array of strings, as a tokenizer's vocabulary is
                    out.writeBytes(le(4).putInt(9).array());
                    out.writeBytes(le(4).putInt(8).array());
                    out.writeBytes(le(8).putLong(a.length).array());
                    for (String s : a) string(out, s);
                }
                case float[] a -> {
                    out.writeBytes(le(4).putInt(9).array());
                    out.writeBytes(le(4).putInt(6).array());
                    out.writeBytes(le(8).putLong(a.length).array());
                    for (float f : a) out.writeBytes(le(4).putFloat(f).array());
                }
                default -> throw new IllegalArgumentException(String.valueOf(keysAndValues[i + 1]));
            }
        }
        for (int i = 0; i < tensors.size(); i++) {
            string(out, tensors.get(i));
            out.writeBytes(le(4).putInt(1).array());        // one dimension
            out.writeBytes(le(8).putLong(1).array());       // of one
            out.writeBytes(le(4).putInt(0).array());        // F32
            out.writeBytes(le(8).putLong(32L * i).array()); // its offset in the data
        }
        return out.toByteArray();
    }

    private static ByteBuffer le(int n) { return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN); }

    private static void string(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeBytes(le(8).putLong(b.length).array());
        out.writeBytes(b);
    }

    private Path write(String name, byte[] bytes) throws Exception {
        Path p = dir.resolve(name);
        Files.write(p, bytes);
        return p;
    }

    /**
     * Pooling types as llama.cpp's converter writes them (a uint32), from the headers of Qwen3-Embedding 0.6B (last
     * token), embeddinggemma-2 (mean), Qwen3-Reranker (rank), Kokoro (none) and Qwen3 0.6B (none written).
     */
    @Test void anEmbeddingModelIsToldByItsPoolingType() throws Exception {
        assertEquals(Optional.of(true), GgufHeader.embedding(write("qwen3-embedding.gguf",
                gguf("general.architecture", "qwen3", "qwen3.pooling_type", 3L))));
        assertEquals(Optional.of(true), GgufHeader.embedding(write("embeddinggemma.gguf",
                gguf("general.architecture", "gemma-embedding2", "gemma-embedding2.pooling_type", 1L))));
        assertEquals(Optional.of(true), GgufHeader.embedding(write("bge.gguf",   // CLS, written as an int32 by some tools
                gguf("general.architecture", "bert", "bert.pooling_type", 2))));
        assertEquals(Optional.of(false), GgufHeader.embedding(write("reranker.gguf",
                gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L, "qwen3.classifier.output_labels", new String[] {"yes", "no"}))));
        assertEquals(Optional.of(false), GgufHeader.embedding(write("kokoro.gguf",
                gguf("general.architecture", "kokoro", "kokoro.pooling_type", 0L))));
        assertEquals(Optional.empty(), GgufHeader.embedding(write("qwen3.gguf", gguf("general.architecture", "qwen3", "general.type", "model"))));
        // another architecture's key isn't this model's
        assertEquals(Optional.empty(), GgufHeader.embedding(write("odd.gguf", gguf("general.architecture", "qwen3", "bert.pooling_type", 1L))));
        assertEquals(Optional.empty(), GgufHeader.embedding(write("none.gguf", gguf("qwen3.pooling_type", 3L))));   // no architecture
        assertEquals(Optional.empty(), GgufHeader.embedding(write("text.gguf", "not a gguf".getBytes(StandardCharsets.US_ASCII))));
        assertEquals(Optional.empty(), GgufHeader.embedding(dir.resolve("missing.gguf")));
    }

    /** A reranker by its rank pooling type (4), and nothing else: not an embedding model, a chat model or a non-GGUF. */
    @Test void aRerankerIsToldByItsPoolingType() throws Exception {
        assertTrue(GgufHeader.reranker(write("reranker.gguf",
                gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L, "qwen3.classifier.output_labels", new String[] {"yes", "no"}))));
        assertTrue(GgufHeader.reranker(write("bge-reranker.gguf", gguf("general.architecture", "bert", "bert.pooling_type", 4))));
        assertFalse(GgufHeader.reranker(write("embedding.gguf", gguf("general.architecture", "qwen3", "qwen3.pooling_type", 3L))));
        assertFalse(GgufHeader.reranker(write("qwen3.gguf", gguf("general.architecture", "qwen3"))));
        assertFalse(GgufHeader.reranker(write("odd.gguf", gguf("general.architecture", "qwen3", "bert.pooling_type", 4L))));
        assertFalse(GgufHeader.reranker(write("text.gguf", "not a gguf".getBytes(StandardCharsets.US_ASCII))));
        assertFalse(GgufHeader.reranker(dir.resolve("missing.gguf")));
    }

    /**
     * A text encoder that pools, with no pooling type in its header (an older conversion's BERT, MiniLM or BGE) or
     * none, is unpooled, for each such architecture llama.cpp has (#748); with one that embeds or reranks it isn't, nor
     * is a decoder or an encoder for another model, with or without one.
     */
    @Test void anEncoderThatPoolsNothingIsUnpooled() {
        for (String arch : GgufHeader.POOLING_ARCHITECTURES) {
            assertEquals(Optional.of(arch), GgufHeader.unpooled(Map.of("general.architecture", arch, "tokenizer.ggml.model", "bert")), arch);
            assertEquals(Optional.of(arch), GgufHeader.unpooled(Map.of("general.architecture", arch, arch + ".pooling_type", 0L)), arch + ", none");
            assertEquals(Optional.empty(), GgufHeader.unpooled(Map.of("general.architecture", arch, arch + ".pooling_type", 1L)), arch + ", mean");
            assertEquals(Optional.empty(), GgufHeader.unpooled(Map.of("general.architecture", arch, arch + ".pooling_type", 4L)), arch + ", rank");
        }
        assertEquals(Optional.empty(), GgufHeader.unpooled(Map.of("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2")));
        assertEquals(Optional.empty(), GgufHeader.unpooled(Map.of("general.architecture", "t5encoder")));
        assertEquals(Optional.empty(), GgufHeader.unpooled(Map.of()));
    }

    /**
     * The positions a learnt table holds are the architecture's own {@code context_length}, for each architecture with
     * such a table; none for another architecture, a length that is 0, negative or missing, or a header that names no
     * architecture; and no more than an int counts.
     */
    @Test void learntPositionsAreTheContextLengthOfAnArchitectureWithATable() {
        for (String arch : GgufHeader.LEARNT_POSITION_ARCHITECTURES) {
            assertEquals(OptionalInt.of(512), GgufHeader.learntPositions(Map.of("general.architecture", arch, arch + ".context_length", 512L)), arch);
            assertEquals(OptionalInt.empty(), GgufHeader.learntPositions(Map.of("general.architecture", arch)), arch + ", no length");
            assertEquals(OptionalInt.empty(), GgufHeader.learntPositions(Map.of("general.architecture", arch, arch + ".context_length", 0L)), arch + ", 0");
            assertEquals(OptionalInt.empty(), GgufHeader.learntPositions(Map.of("general.architecture", arch, arch + ".context_length", -1L)), arch + ", negative");
            assertEquals(OptionalInt.of(Integer.MAX_VALUE), GgufHeader.learntPositions(Map.of("general.architecture", arch, arch + ".context_length", 1L << 40)), arch + ", huge");
        }
        assertEquals(OptionalInt.empty(), GgufHeader.learntPositions(Map.of("general.architecture", "llama", "llama.context_length", 4096L)));
        assertEquals(OptionalInt.empty(), GgufHeader.learntPositions(Map.of("bert.context_length", 512L)));
    }

    /** The pooling type by llama.h's name for it, of the header's own architecture; none for one it hasn't, or doesn't name. */
    @Test void thePoolingTypeIsNamedAsLlamaHNamesIt() {
        String[] names = {"none", "mean", "cls", "last", "rank"};
        for (int n = 0; n < names.length; n++) {
            assertEquals(Optional.of(names[n]), GgufHeader.poolingType(Map.of("general.architecture", "qwen3", "qwen3.pooling_type", (long) n)));
            assertEquals(Optional.of(names[n]), GgufHeader.poolingType(Map.of("general.architecture", "bert", "bert.pooling_type", n)));   // an int32
        }
        assertEquals(Optional.empty(), GgufHeader.poolingType(Map.of("general.architecture", "qwen3")));
        assertEquals(Optional.empty(), GgufHeader.poolingType(Map.of("general.architecture", "qwen3", "bert.pooling_type", 1L)));
        assertEquals(Optional.empty(), GgufHeader.poolingType(Map.of("general.architecture", "qwen3", "qwen3.pooling_type", 5L)));
        assertEquals(Optional.empty(), GgufHeader.poolingType(Map.of("general.architecture", "qwen3", "qwen3.pooling_type", -1)));
        assertEquals(Optional.empty(), GgufHeader.poolingType(Map.of()));
    }

    /**
     * A header read from a stream stops before the first key the caller stops at (the tokenizer's, whose arrays aren't
     * then read), or at the end of the metadata; a stream that ends before either, or isn't a GGUF, gives nothing, as
     * the keys not reached may have said otherwise.
     */
    @Test void aHeaderIsReadFromAStreamUntilTheCallerStops() {
        byte[] embedding = gguf("general.architecture", "qwen3", "qwen3.pooling_type", 3L, "tokenizer.ggml.tokens",
                new String[] {"a", "b"}, "tokenizer.ggml.model", "gpt2");
        Predicate<String> tokenizer = k -> k.startsWith("tokenizer.");
        assertEquals(Optional.of(Map.of("general.architecture", "qwen3", "qwen3.pooling_type", 3L)),
                GgufHeader.readUntil(new ByteArrayInputStream(embedding), tokenizer));
        // up to the tokenizer's key is enough: the bytes after it aren't needed
        int at = indexOf(embedding, "tokenizer.ggml.tokens".getBytes(StandardCharsets.US_ASCII)) + "tokenizer.ggml.tokens".length();
        assertEquals(Optional.of(Map.of("general.architecture", "qwen3", "qwen3.pooling_type", 3L)),
                GgufHeader.readUntil(new ByteArrayInputStream(Arrays.copyOf(embedding, at)), tokenizer));
        // cut short before it: what wasn't read may have been the pooling type
        assertEquals(Optional.empty(), GgufHeader.readUntil(new ByteArrayInputStream(Arrays.copyOf(embedding, at - 30)), tokenizer));
        // never stopped: the whole metadata, arrays left out
        assertEquals(Optional.of(Map.of("general.architecture", "qwen3", "qwen3.pooling_type", 3L, "tokenizer.ggml.model", "gpt2")),
                GgufHeader.readUntil(new ByteArrayInputStream(embedding), k -> false));
        assertEquals(Optional.empty(), GgufHeader.readUntil(new ByteArrayInputStream("not a gguf".getBytes(StandardCharsets.US_ASCII)), tokenizer));
        assertEquals(Optional.empty(), GgufHeader.readUntil(new ByteArrayInputStream(new byte[0]), tokenizer));
    }

    /**
     * A hostile header from the network gives nothing, at once and without throwing: an absurd key length, an array
     * whose byte count overflows a long or whose count is negative as one, an unknown value type, arrays nested a
     * million deep, and more keys than the bytes hold. A pooling type after the tokenizer isn't reached, so isn't said.
     */
    @Test void aHostileHeaderFromAStreamGivesNothing() {
        Predicate<String> tokenizer = k -> k.startsWith("tokenizer.");
        byte[] longKey = gguf("k", "v");
        ByteBuffer.wrap(longKey).order(ByteOrder.LITTLE_ENDIAN).putLong(24, 1L << 40);
        var hostile = new java.util.ArrayList<byte[]>(List.of(longKey));
        for (long n : new long[] {1L << 62, -1L}) {
            var b = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
            b.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(0).putLong(2);
            b.putLong(1).put((byte) 'a').putInt(9).putInt(10).putLong(n);
            b.putLong(1).put((byte) 'b').putInt(7).put((byte) 1);
            hostile.add(Arrays.copyOf(b.array(), b.position()));
        }
        var unknown = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        unknown.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(0).putLong(1).putLong(1).put((byte) 'x').putInt(13);
        hostile.add(Arrays.copyOf(unknown.array(), unknown.position()));
        var deep = ByteBuffer.allocate(40 + 12 * 1_000_000).order(ByteOrder.LITTLE_ENDIAN);
        deep.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(0).putLong(1).putLong(1).put((byte) 'a').putInt(9);
        while (deep.remaining() >= 12) deep.putInt(9).putLong(1);
        hostile.add(deep.array());
        byte[] manyKeys = gguf("general.architecture", "qwen3");
        ByteBuffer.wrap(manyKeys).order(ByteOrder.LITTLE_ENDIAN).putLong(16, Long.MAX_VALUE);
        hostile.add(manyKeys);
        for (byte[] h : hostile)
            assertEquals(Optional.empty(), GgufHeader.readUntil(new ByteArrayInputStream(h), tokenizer));
        assertEquals(Optional.of(Map.of("general.architecture", "bert")), GgufHeader.readUntil(new ByteArrayInputStream(gguf(
                "general.architecture", "bert", "tokenizer.ggml.model", "bert", "bert.pooling_type", 2L)), tokenizer));
    }

    private static int indexOf(byte[] in, byte[] what) {
        for (int i = 0; i + what.length <= in.length; i++)
            if (Arrays.equals(in, i, i + what.length, what, 0, what.length)) return i;
        throw new AssertionError("not found");
    }

    /** A stems.cpp GGUF by its stems.model key, whatever its architecture; nothing else is one. */
    @Test void aStemsModelIsToldByItsStemsModelKey() throws Exception {
        assertTrue(GgufHeader.stems(write("htdemucs.gguf", gguf("general.architecture", "htdemucs", "stems.model", "htdemucs",
                "stems.sources", new String[] {"drums", "bass", "other", "vocals"}, "stems.samplerate", 44100))));
        assertTrue(GgufHeader.stems(write("roformer.gguf", gguf("general.architecture", "mel_band_roformer", "stems.model", "kim"))));
        assertFalse(GgufHeader.stems(write("qwen3.gguf", gguf("general.architecture", "qwen3"))));
        assertFalse(GgufHeader.stems(write("arch-only.gguf", gguf("general.architecture", "htdemucs"))), "stems.cpp writes the key");
        assertFalse(GgufHeader.stems(write("text.gguf", "not a gguf".getBytes(StandardCharsets.US_ASCII))));
        assertFalse(GgufHeader.stems(dir.resolve("missing.gguf")));
    }

    /**
     * An encoder for another model to use, by its architecture: t5encoder (UMT5-XXL, a text encoder that image and video
     * models use) and clip (a projector). Not an encoder-only model that embeds (bert), nor a T5 that decodes too (#590).
     */
    @Test void anEncoderForAnotherModelIsToldByItsArchitecture() throws Exception {
        assertEquals(Optional.of("t5encoder"), GgufHeader.encoderOnly(write("umt5-xxl-encoder-Q8_0.gguf",
                gguf("general.architecture", "t5encoder", "tokenizer.ggml.model", "t5"))));
        assertEquals(Optional.of("clip"), GgufHeader.encoderOnly(write("mmproj-F16.gguf",
                gguf("general.architecture", "clip", "clip.has_vision_encoder", true))));
        for (String arch : List.of("t5", "bert", "nomic-bert", "qwen3"))
            assertEquals(Optional.empty(), GgufHeader.encoderOnly(write(arch + ".gguf", gguf("general.architecture", arch))), arch);
        assertEquals(Optional.empty(), GgufHeader.encoderOnly(write("text.gguf", "not a gguf".getBytes(StandardCharsets.US_ASCII))));
        assertEquals(Optional.empty(), GgufHeader.encoderOnly(dir.resolve("missing.gguf")));
        // the one set that Studio's listing and lookups, the server and in-process providers all ask
        assertEquals(Set.of("t5encoder", "clip"), GgufHeader.ENCODER_ARCHITECTURES);
    }

    @Test void readsScalarsAndStringsPastArrays() throws Exception {
        Path p = write("m.gguf", gguf("tokenizer.ggml.tokens", new String[] {"a", "bc"}, "scores", new float[] {1f, 2f},
                "general.architecture", "qwen3", "qwen3.block_count", 28, "clip.has_vision_encoder", true));
        assertEquals(Map.of("general.architecture", "qwen3", "qwen3.block_count", 28, "clip.has_vision_encoder", true),
                GgufHeader.read(p));
    }

    @Test void aVoiceOrATranscriberIsOnlySpeech() throws Exception {
        assertTrue(GgufHeader.onlySpeech(write("tts.gguf", gguf("clip.has_gen_audio_encoder", true, "clip.gen.audio.projector_type", "soprano"))));
        assertTrue(GgufHeader.onlySpeech(write("clone.gguf", gguf("clip.has_audio_encoder", true, "clip.audio.projector_type", "zonos3_spkenc",
                "clip.has_gen_audio_encoder", true, "clip.gen.audio.projector_type", "zonos3_gen"))));
        assertTrue(GgufHeader.onlySpeech(write("asr.gguf", gguf("clip.has_audio_encoder", true, "clip.audio.projector_type", "qwen3a"))));
        // An unknown voice can't answer in Chat, so it stays out.
        assertTrue(GgufHeader.onlySpeech(write("new-tts.gguf", gguf("clip.has_gen_audio_encoder", true))));
    }

    @Test void anAudioChatModelIsNotOnlySpeech() throws Exception {
        // LFM3-Audio hears and speaks, and chats in text.
        assertFalse(GgufHeader.onlySpeech(write("lfm3.gguf", gguf("clip.has_audio_encoder", true, "clip.audio.projector_type", "lfm3a",
                "clip.has_gen_audio_encoder", true, "clip.gen.audio.projector_type", "lfm3a_gen"))));
        // Ultravox, Voxtral, Qwen2.5-Omni hear audio and answer in text; so does any listener not known to transcribe.
        assertFalse(GgufHeader.onlySpeech(write("voxtral.gguf", gguf("clip.has_audio_encoder", true, "clip.audio.projector_type", "voxtral"))));
        assertFalse(GgufHeader.onlySpeech(write("vision.gguf", gguf("clip.has_vision_encoder", true, "clip.has_audio_encoder", false))));
        // Qwen3-Omni hears with Qwen3-ASR's encoder (qwen3a) but sees too, and chats.
        assertFalse(GgufHeader.onlySpeech(write("omni.gguf", gguf("clip.has_vision_encoder", true, "clip.vision.projector_type", "qwen3vl_merger",
                "clip.has_audio_encoder", true, "clip.audio.projector_type", "qwen3a"))));
    }

    @Test void anAudioOnlyProjectorNamesItsTypeWithoutTheAudioPrefix() throws Exception {
        // A projector with one modality is written with clip.projector_type, as GLM-ASR's and Voxtral's are.
        assertTrue(GgufHeader.onlySpeech(write("glm-asr.gguf", gguf("clip.has_audio_encoder", true, "clip.projector_type", "glma"))));
        assertFalse(GgufHeader.onlySpeech(write("voxtral1.gguf", gguf("clip.has_audio_encoder", true, "clip.projector_type", "voxtral"))));
    }

    @Test void notAGgufOrCutShortIsReadAsFarAsItGoes() throws Exception {
        assertEquals(Map.of(), GgufHeader.read(write("zeros.gguf", new byte[64])));
        assertEquals(Map.of(), GgufHeader.read(dir.resolve("missing.gguf")));
        byte[] whole = gguf("general.architecture", "llama", "clip.has_audio_encoder", true);
        Path cut = write("cut.gguf", Arrays.copyOf(whole, whole.length - 1));
        assertEquals(Map.of("general.architecture", "llama"), GgufHeader.read(cut));
        assertFalse(GgufHeader.onlySpeech(cut));
    }

    @Test void aStringCutShortIsNotRead() throws Exception {
        byte[] whole = gguf("general.architecture", "llama", "general.name", "Llama 3");
        assertEquals(Map.of("general.architecture", "llama"), GgufHeader.read(write("cut.gguf", Arrays.copyOf(whole, whole.length - 2))));
    }

    @Test void readsEveryScalarTypeAndStopsAtAnUnknownOne() throws Exception {
        var b = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
        b.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(0).putLong(13);
        b.putLong(2).put("u8".getBytes()).putInt(0).put((byte) 0xff);
        b.putLong(2).put("i8".getBytes()).putInt(1).put((byte) -1);
        b.putLong(3).put("u16".getBytes()).putInt(2).putShort((short) 0xffff);
        b.putLong(3).put("i16".getBytes()).putInt(3).putShort((short) -1);
        b.putLong(3).put("u32".getBytes()).putInt(4).putInt(-1);
        b.putLong(3).put("i32".getBytes()).putInt(5).putInt(-1);
        b.putLong(3).put("f32".getBytes()).putInt(6).putFloat(1.5f);
        b.putLong(4).put("bool".getBytes()).putInt(7).put((byte) 1);
        b.putLong(3).put("u64".getBytes()).putInt(10).putLong(1L << 40);
        b.putLong(3).put("i64".getBytes()).putInt(11).putLong(-1);
        b.putLong(3).put("f64".getBytes()).putInt(12).putDouble(2.5);
        b.putLong(1).put("x".getBytes()).putInt(13).put((byte) 0);
        b.putLong(5).put("after".getBytes()).putInt(7).put((byte) 1);
        assertEquals(Map.ofEntries(Map.entry("u8", 255), Map.entry("i8", -1), Map.entry("u16", 65535), Map.entry("i16", -1),
                        Map.entry("u32", 4294967295L), Map.entry("i32", -1), Map.entry("f32", 1.5f), Map.entry("bool", true),
                        Map.entry("u64", 1L << 40), Map.entry("i64", -1L), Map.entry("f64", 2.5)),
                GgufHeader.read(write("types.gguf", Arrays.copyOf(b.array(), b.position()))));
    }

    @Test void anArrayLongerThanTheFileStopsTheRead() throws Exception {
        // Skipping past the end of the file ends the read rather than spinning on a skip that makes no progress:
        // an array cut short, and one claiming 2^40 floats.
        byte[] whole = gguf("general.architecture", "llama", "scores", new float[] {1f, 2f});
        assertEquals(Map.of("general.architecture", "llama"), GgufHeader.read(write("cut.gguf", Arrays.copyOf(whole, whole.length - 1))));
        ByteBuffer.wrap(whole).order(ByteOrder.LITTLE_ENDIAN).putLong(whole.length - 16, 1L << 40);
        assertEquals(Map.of("general.architecture", "llama"), GgufHeader.read(write("long.gguf", whole)));
    }

    /** A string value too long to be metadata is passed over, and the keys after it are still read. */
    @Test void aStringValuePastTheLimitIsPassedOver() throws Exception {
        assertEquals(Map.of("general.architecture", "qwen3"), GgufHeader.read(write("long.gguf",
                gguf("general.name", "x".repeat((1 << 20) + 1), "general.architecture", "qwen3"))));
    }

    @Test void anAbsurdStringLengthStopsTheRead() throws Exception {
        byte[] b = gguf("k", "v");
        // The key's length (bytes 24..31) claims 2^40 bytes.
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putLong(24, 1L << 40);
        assertEquals(Map.of(), GgufHeader.read(write("huge.gguf", b)));
    }

    @Test void aHostileArrayStopsTheReadWithoutThrowing() throws Exception {
        // An array claiming 2^62 u64s (its byte count overflows a long) or 2^63+ elements (negative as a long).
        // An array of an element type GGUF doesn't have.
        var bad = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        bad.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(0).putLong(2);
        bad.putLong(1).put((byte) 'a').putInt(9).putInt(13).putLong(1).put((byte) 0);
        bad.putLong(1).put((byte) 'b').putInt(7).put((byte) 1);
        assertEquals(Map.of(), GgufHeader.read(write("bad.gguf", Arrays.copyOf(bad.array(), bad.position()))));
        for (long n : new long[] {1L << 62, -1L}) {
            var b = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
            b.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(0).putLong(2);
            b.putLong(1).put((byte) 'a').putInt(9).putInt(10).putLong(n);
            b.putLong(1).put((byte) 'b').putInt(7).put((byte) 1);
            assertEquals(Map.of(), GgufHeader.read(write("array.gguf", Arrays.copyOf(b.array(), b.position()))));
        }
        // Arrays nested a million deep (llama.cpp rejects any nesting) would overflow the stack.
        var deep = ByteBuffer.allocate(40 + 12 * 1_000_000).order(ByteOrder.LITTLE_ENDIAN);
        deep.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(0).putLong(1).putLong(1).put((byte) 'a').putInt(9);
        while (deep.remaining() >= 12) deep.putInt(9).putLong(1);
        assertEquals(Map.of(), GgufHeader.read(write("deep.gguf", deep.array())));
    }

    /** The model card's tags are the one array kept (#711); the key after them is read as before; other arrays aren't kept. */
    @Test void theModelCardsTagsAreKept() throws Exception {
        var h = GgufHeader.read(write("tts.gguf", gguf("general.architecture", "gpt2",
                GgufHeader.TAGS, new String[]{"text-to-speech", "speech"},
                "tokenizer.ggml.tokens", new String[]{"a", "b"}, "tokenizer.ggml.model", "gpt2")));
        assertEquals(List.of("text-to-speech", "speech"), h.get(GgufHeader.TAGS));
        assertEquals("gpt2", h.get("tokenizer.ggml.model"));
        assertFalse(h.containsKey("tokenizer.ggml.tokens"));
    }

    /**
     * Read over the network, the tags come before the tokenizer, as llama.cpp's converter writes them, so a read that
     * stops at the tokenizer has them; one cut short inside them gives nothing. Tags that nest arrays, or claim more
     * strings than the bytes hold, are a hostile header's: nothing either.
     */
    @Test void aHeaderFromAStreamHasItsTags() {
        Predicate<String> tokenizer = k -> k.startsWith("tokenizer.");
        byte[] tts = gguf("general.architecture", "gpt2", GgufHeader.TAGS, new String[]{"text-to-speech"},
                "tokenizer.ggml.model", "gpt2", "tokenizer.ggml.tokens", new String[]{"a"});
        var h = GgufHeader.readUntil(new ByteArrayInputStream(tts), tokenizer).orElseThrow();
        assertEquals(List.of("text-to-speech"), h.get(GgufHeader.TAGS));
        assertTrue(GgufHeader.speech(h));
        int at = indexOf(tts, "text-to-speech".getBytes(StandardCharsets.US_ASCII)) + 4;
        assertEquals(Optional.empty(), GgufHeader.readUntil(new ByteArrayInputStream(Arrays.copyOf(tts, at)), tokenizer));
        for (int[] shape : new int[][]{{9, 1}, {8, Integer.MAX_VALUE}}) {   // nested arrays; strings the bytes don't hold
            var b = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN);
            byte[] key = GgufHeader.TAGS.getBytes(StandardCharsets.US_ASCII);
            b.put("GGUF".getBytes(StandardCharsets.US_ASCII)).putInt(3).putLong(0).putLong(2);
            b.putLong(key.length).put(key).putInt(9).putInt(shape[0]).putLong(shape[1]).putInt(9).putLong(1);
            assertEquals(Optional.empty(), GgufHeader.readUntil(new ByteArrayInputStream(Arrays.copyOf(b.array(), b.position())), tokenizer));
        }
    }

    /** Tags that aren't a card's (too many, too long, not strings) are passed over, and the read goes on past them. */
    @Test void tagsThatArentACardsArePassedOver() throws Exception {
        String[] many = new String[257];
        Arrays.fill(many, "t");
        String[] tooLong = {"text-to-speech", "x".repeat(257), "speech"};
        for (Object tags : new Object[]{many, tooLong, new float[]{1f, 2f}}) {
            var h = GgufHeader.read(write("odd.gguf", gguf(GgufHeader.TAGS, tags, "general.architecture", "qwen3")));
            assertFalse(h.containsKey(GgufHeader.TAGS));
            assertEquals("qwen3", h.get("general.architecture"));
        }
    }

    /**
     * A TTS model on a chat model's architecture says so by its card's tags (#711): Chatterbox's (gpt2) and Soprano's
     * (qwen3), as their headers have them. A model that speaks and also chats (LFM3-Audio's tags), or whose tags say
     * both, isn't; nor is one with no tags, as an Orpheus quant may be.
     */
    @Test void aSpeechModelOnAChatArchitectureSaysSoByItsTags() throws Exception {
        assertTrue(GgufHeader.speech(GgufHeader.read(write("chatterbox.gguf", gguf("general.architecture", "gpt2",
                GgufHeader.TAGS, new String[]{"text-to-speech", "speech", "speech-generation", "voice-cloning"})))));
        assertTrue(GgufHeader.speech(GgufHeader.read(write("soprano.gguf", gguf("general.architecture", "qwen3",
                GgufHeader.TAGS, new String[]{"text-to-speech"})))));
        assertTrue(GgufHeader.speech(GgufHeader.read(write("sfx.gguf", gguf("general.architecture", "qwen3",
                GgufHeader.TAGS, new String[]{"text-to-audio"})))));
        assertTrue(GgufHeader.speech(GgufHeader.read(write("kokoro.gguf", gguf("general.architecture", "kokoro")))));
        assertFalse(GgufHeader.speech(GgufHeader.read(write("lfm3.gguf", gguf("general.architecture", "lfm3",
                GgufHeader.TAGS, new String[]{"liquid", "audio", "speech", "conversational", "any-to-any"})))));
        assertFalse(GgufHeader.speech(GgufHeader.read(write("both.gguf", gguf("general.architecture", "llama",
                GgufHeader.TAGS, new String[]{"text-to-speech", "text-generation"})))));
        assertFalse(GgufHeader.speech(GgufHeader.read(write("orpheus.gguf", gguf("general.architecture", "llama")))));
        assertFalse(GgufHeader.speech(GgufHeader.read(write("chat.gguf", gguf("general.architecture", "qwen3",
                GgufHeader.TAGS, new String[]{"text-generation"})))));
    }

    /** Keeping the tags must leave the byte count right: the tensors' table after them, and where their data begins. */
    @Test void tagsLeaveTheTensorsAndTheDataStartRight() throws Exception {
        byte[] head = gguf("general.architecture", "gpt2", GgufHeader.TAGS, new String[]{"text-to-speech", "speech"},
                "tokenizer.ggml.tokens", new String[]{"a", "b"});
        var out = new ByteArrayOutputStream();
        head[8] = 1;   // one tensor
        out.writeBytes(head);
        string(out, "blk.0.a");
        out.writeBytes(le(4).putInt(1).array());       // one dimension
        out.writeBytes(le(8).putLong(8).array());
        out.writeBytes(le(4).putInt(0).array());       // type
        out.writeBytes(le(8).putLong(96).array());     // offset
        var c = GgufHeader.contents(write("t.gguf", out.toByteArray()));
        assertEquals(List.of("text-to-speech", "speech"), c.metadata().get(GgufHeader.TAGS));
        assertEquals(List.of(new GgufHeader.Tensor("blk.0.a", 0, 96)), c.tensors());
        assertEquals(Math.ceilDiv(out.size(), 32) * 32L, c.dataStart());
    }

    /** An empty tags array, one with an entry that isn't UTF-8, and a key repeated: none breaks the read after it. */
    @Test void emptyBadlyEncodedAndRepeatedTagsAreRead() throws Exception {
        var h = GgufHeader.read(write("e.gguf", gguf(GgufHeader.TAGS, new String[0], "general.architecture", "qwen3")));
        assertEquals(List.of(), h.get(GgufHeader.TAGS));
        assertEquals("qwen3", h.get("general.architecture"));
        assertFalse(GgufHeader.speech(h));
        byte[] bad = gguf(GgufHeader.TAGS, new String[]{"text-to-speech", "@@@@"}, "general.architecture", "qwen3");
        int at = indexOf(bad, "@@@@".getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < 4; i++) bad[at + i] = (byte) 0xff;
        h = GgufHeader.read(write("bad.gguf", bad));
        assertEquals(2, ((List<?>) h.get(GgufHeader.TAGS)).size());
        assertEquals("qwen3", h.get("general.architecture"));
        h = GgufHeader.read(write("twice.gguf", gguf(GgufHeader.TAGS, new String[]{"text-to-speech"},
                GgufHeader.TAGS, new String[]{"text-generation"}, "general.architecture", "qwen3")));
        assertEquals(List.of("text-generation"), h.get(GgufHeader.TAGS));
        assertFalse(GgufHeader.speech(h));
    }

    /** A header of one tensor of one dimension, named {@code name}. */
    private static byte[] oneTensor(String name) { return gguf(List.of(name), "general.architecture", "ltxv"); }

    /** Each engine's GGML_MAX_NAME, as Fornax4j builds it (#930). */
    @Test void eachEnginesNameLimitIsAsItIsBuilt() {
        assertEquals(160, GgufHeader.nameLimit("stable-diffusion.cpp"));
        assertEquals(128, GgufHeader.nameLimit("acestep.cpp"));
        assertEquals(128, GgufHeader.nameLimit("yue2.cpp"));
        assertEquals(64, GgufHeader.nameLimit("llama.cpp"));
        assertEquals(64, GgufHeader.nameLimit("whisper.cpp"));
        assertEquals(64, GgufHeader.nameLimit(null));
        assertEquals(java.util.Optional.empty(), GgufHeader.nameTooLong(159, "stable-diffusion.cpp"));
        assertEquals(java.util.Optional.of("a tensor name of 160 bytes, longer than stable-diffusion.cpp takes (159 at most)"),
                GgufHeader.nameTooLong(160, "stable-diffusion.cpp"));
        assertEquals(java.util.Optional.of("a tensor name of 64 bytes, longer than llama.cpp takes (63 at most)"),
                GgufHeader.nameTooLong(64, null));
    }

    /** A table is read for any engine: its longest name is kept for the one that loads it to hold it to. */
    @Test void aTableKeepsItsLongestNameRatherThanRefusingPastGgmlsDefault() {
        String name = "video_embeddings_connector.transformer_1d_blocks.0.attn1.to_gate_logits.weight";   // 78 bytes
        var t = GgufHeader.table(new java.io.ByteArrayInputStream(gguf(List.of("w", name, "b"), "general.architecture", "ltxv")))
                .orElseThrow();
        assertEquals(name.length(), t.longestName());
        assertEquals(java.util.Set.of("w", name, "b"), t.shapes().keySet());
        assertEquals(1023, GgufHeader.table(new java.io.ByteArrayInputStream(oneTensor("x".repeat(1023)))).orElseThrow().longestName());
        // past any engine's: a damaged header
        assertTrue(GgufHeader.table(new java.io.ByteArrayInputStream(oneTensor("x".repeat(1024)))).isEmpty());
    }

    @Test void contentsHoldsNamesToTheEngineThatLoadsTheFile() throws Exception {
        Path file = write("long.gguf", oneTensor("t".repeat(70)));
        var e = assertThrows(java.io.IOException.class, () -> GgufHeader.contents(file));
        assertEquals("a tensor name of 70 bytes, longer than llama.cpp takes (63 at most)", e.getMessage());
        assertEquals("t".repeat(70), GgufHeader.contents(file, "acestep.cpp").tensors().get(0).name());
        var past = assertThrows(java.io.IOException.class,
                () -> GgufHeader.contents(write("longer.gguf", oneTensor("t".repeat(130))), "acestep.cpp"));
        assertEquals("a tensor name of 130 bytes, longer than acestep.cpp takes (127 at most)", past.getMessage());
    }

    /** A name is counted in its UTF-8 bytes, as ggml counts it, not in characters: by the reader and a table built alike. */
    @Test void aNamesLengthIsItsUtf8BytesNotItsCharacters() throws Exception {
        String name = "é".repeat(35);   // 35 characters, 70 bytes
        var read = GgufHeader.table(new java.io.ByteArrayInputStream(oneTensor(name))).orElseThrow();
        assertEquals(70, read.longestName());
        assertEquals(70, new GgufHeader.Table(read.metadata(), read.shapes()).longestName());
        Path file = write("utf8.gguf", oneTensor(name));
        assertEquals("a tensor name of 70 bytes, longer than llama.cpp takes (63 at most)",
                assertThrows(java.io.IOException.class, () -> GgufHeader.contents(file)).getMessage());
        assertEquals(name, GgufHeader.contents(file, "stable-diffusion.cpp").tensors().get(0).name());
    }
}
