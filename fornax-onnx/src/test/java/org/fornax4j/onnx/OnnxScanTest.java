package org.fornax4j.onnx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Hand-built ONNX protobufs, well formed and hostile, through {@link OnnxScan}. */
class OnnxScanTest {

    // ---- a tiny protobuf writer: just what the tests need

    static final class Pb {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Pb raw(int... bytes) {
            for (int b : bytes) out.write(b);
            return this;
        }

        Pb varintRaw(long v) {
            while ((v & ~0x7fL) != 0) {
                out.write((int) ((v & 0x7f) | 0x80));
                v >>>= 7;
            }
            out.write((int) v);
            return this;
        }

        Pb varint(int field, long v) {
            return varintRaw((long) field << 3).varintRaw(v);
        }

        Pb bytes(int field, byte[] b) {
            varintRaw(((long) field << 3) | 2).varintRaw(b.length);
            out.writeBytes(b);
            return this;
        }

        Pb str(int field, String s) {
            return bytes(field, s.getBytes(StandardCharsets.UTF_8));
        }

        Pb msg(int field, Pb m) {
            return bytes(field, m.build());
        }

        byte[] build() {
            return out.toByteArray();
        }
    }

    static Pb pb() {
        return new Pb();
    }

    static Pb opset(String domain, long version) {
        return pb().str(1, domain).varint(2, version);
    }

    static Pb node(String op, String domain) {
        var n = pb().str(1, "x").str(2, "y").str(4, op);
        return domain == null ? n : n.str(7, domain);
    }

    static Pb entry(String k, String v) {
        return pb().str(1, k).str(2, v);
    }

    static Pb externalTensor(String location, String offset, String length) {
        var t = pb().varint(1, 4).varint(2, 1).str(8, "w").varint(14, 1).msg(13, entry("location", location));
        if (offset != null) t.msg(13, entry("offset", offset));
        if (length != null) t.msg(13, entry("length", length));
        return t;
    }

    static Pb model(Pb graph) {
        return pb().varint(1, 8).str(2, "test").msg(8, opset("", 17)).msg(7, graph);
    }

    static OnnxScan.Report scan(Pb model) {
        return scan(model, OnnxScan.Policy.standard());
    }

    static OnnxScan.Report scan(Pb model, OnnxScan.Policy policy) {
        return OnnxScan.scan(ByteBuffer.wrap(model.build()), policy);
    }

    static void refused(Pb model, String words) {
        refused(model.build(), OnnxScan.Policy.standard(), words);
    }

    static void refused(byte[] model, OnnxScan.Policy policy, String words) {
        var e = assertThrows(ModelRefused.class, () -> OnnxScan.scan(ByteBuffer.wrap(model), policy));
        assertTrue(e.getMessage().contains(words), e.getMessage());
    }

    static final OnnxScan.Policy SIBLING = OnnxScan.Policy.standard().withSiblings(Map.of("model.onnx_data", 1000L));

    // ---- what passes

    @Test
    void readsOpsetsOpTypesAndIrVersion() {
        var graph = pb().msg(1, node("MatMul", null)).msg(1, node("MatMulNBits", "com.microsoft"))
                .msg(5, pb().varint(1, 2).varint(2, 1).str(8, "w").bytes(9, new byte[8]));
        var report = scan(model(graph).msg(8, opset("com.microsoft", 1)));
        assertEquals(8, report.irVersion());
        assertEquals(Map.of("", 17L, "com.microsoft", 1L), report.opsets());
        assertEquals(Set.of("MatMul"), report.opTypes().get(""));
        assertEquals(Set.of("MatMulNBits"), report.opTypes().get("com.microsoft"));
        assertTrue(report.external().isEmpty());
        assertEquals(0, report.depth());
    }

    @Test
    void anEmptyFileIsAModelWithNothingInIt() {
        var report = OnnxScan.scan(ByteBuffer.allocate(0), OnnxScan.Policy.standard());
        assertEquals(0, report.irVersion());
        assertTrue(report.opTypes().isEmpty());
    }

    @Test
    void leavesTheBufferWhereItWas() {
        var buffer = ByteBuffer.wrap(model(pb().msg(1, node("Relu", null))).build());
        buffer.position(0);
        OnnxScan.scan(buffer, OnnxScan.Policy.standard());
        assertEquals(0, buffer.position());
    }

    @Test
    void skipsFieldsItDoesntFollowOfEveryWireType() {
        var graph = pb().msg(1, node("Relu", null))
                .raw(0x11).raw(1, 2, 3, 4, 5, 6, 7, 8)        // field 2, fixed64
                .raw(0x1d).raw(1, 2, 3, 4)                    // field 3, fixed32
                .varint(99, 300).str(98, "ignored");
        assertEquals(Set.of("Relu"), scan(model(graph)).opTypes().get(""));
    }

    @Test
    void anExternalTensorInAPinnedSiblingWithinItsSize() {
        var graph = pb().msg(5, externalTensor("model.onnx_data", "100", "900"));
        var report = scan(model(graph), SIBLING);
        assertEquals(List.of(new OnnxScan.ExternalRef("model.onnx_data", 100, 900)), report.external());
    }

    @Test
    void anExternalTensorWithNoLengthRunsToTheEnd() {
        var report = scan(model(pb().msg(5, externalTensor("model.onnx_data", null, null))), SIBLING);
        assertEquals(List.of(new OnnxScan.ExternalRef("model.onnx_data", 0, -1)), report.external());
    }

    @Test
    void aLocalFunctionsOwnDomainIsAllowedAndItsNodesAreChecked() {
        var function = pb().str(1, "Block").str(10, "my.local").msg(7, node("Relu", null)).msg(9, opset("", 17));
        var graph = pb().msg(1, node("Block", "my.local"));
        var report = scan(model(graph).msg(8, opset("my.local", 1)).msg(25, function));
        assertEquals(Set.of("Block"), report.opTypes().get("my.local"));

        var hidden = pb().str(1, "Block").str(10, "my.local").msg(7, node("Evil", "com.example.custom"));
        refused(model(graph).msg(25, hidden), "operator domain");
    }

    @Test
    void subgraphsUpToTheDepthCap() {
        Pb graph = pb().msg(1, node("Relu", null));
        for (int i = 0; i < 16; i++) {
            graph = pb().msg(1, node("If", null).msg(5, pb().str(1, "then_branch").msg(6, graph)));
        }
        assertEquals(16, scan(model(graph)).depth());
        var deeper = pb().msg(1, node("If", null).msg(5, pb().str(1, "then_branch").msg(6, graph)));
        refused(model(deeper), "nest too deeply");
    }

    // ---- external data that is refused

    @Test
    void externalDataWithNoSiblingsPinned() {
        refused(model(pb().msg(5, externalTensor("model.onnx_data", "0", "10"))), "doesn't pin");
    }

    @Test
    void externalDataAtPathsThatArentPlainNames() {
        for (String path : List.of("/etc/passwd", "../model.onnx_data", "sub/model.onnx_data", "..\\x", "C:x",
                ".hidden", "", "a\u0000b", "a\nb")) {
            refused(model(pb().msg(5, externalTensor(path, "0", "1"))).build(), SIBLING, "plain file name");
        }
    }

    @Test
    void externalDataPastTheEndOfItsFile() {
        refused(model(pb().msg(5, externalTensor("model.onnx_data", "1001", null))).build(), SIBLING, "past the end");
        refused(model(pb().msg(5, externalTensor("model.onnx_data", "500", "501"))).build(), SIBLING, "past the end");
        refused(model(pb().msg(5, externalTensor("model.onnx_data", "999999999999999999", "999999999999999999")))
                .build(), SIBLING, "past the end");
    }

    @Test
    void externalDataWithBadNumbersOrKeys() {
        for (String n : List.of("-1", "1e3", " 1", "0x10", "", "9999999999999999999")) {
            refused(model(pb().msg(5, externalTensor("model.onnx_data", n, null))).build(), SIBLING, "offset or length");
        }
        var extraKey = externalTensor("model.onnx_data", "0", "1").msg(13, entry("basepath", "/etc"));
        refused(model(pb().msg(5, extraKey)).build(), SIBLING, "key Fornax doesn't read");
        var twice = externalTensor("model.onnx_data", "0", "1").msg(13, entry("location", "/etc/passwd"));
        refused(model(pb().msg(5, twice)).build(), SIBLING, "malformed");
        var noLocation = pb().str(8, "w").varint(14, 1);
        refused(model(pb().msg(5, noLocation)).build(), SIBLING, "plain file name");
        var oddLocation = pb().str(8, "w").varint(14, 7);
        refused(model(pb().msg(5, oddLocation)).build(), SIBLING, "data location");
        var entriesButDefaultLocation = pb().str(8, "w").msg(13, entry("location", "model.onnx_data"));
        refused(model(pb().msg(5, entriesButDefaultLocation)).build(), SIBLING, "data location");
    }

    @Test
    void externalDataIsFoundWhereverATensorCanBe() {
        var bad = externalTensor("/etc/passwd", "0", "1");
        refused(model(pb().msg(15, pb().msg(1, bad))), "plain file name");                        // sparse values
        refused(model(pb().msg(15, pb().msg(2, bad))), "plain file name");                        // sparse indices
        refused(model(pb().msg(1, node("Constant", null).msg(5, pb().msg(5, bad)))), "plain file name");   // t
        refused(model(pb().msg(1, node("Constant", null).msg(5, pb().msg(10, bad)))), "plain file name");  // tensors
        refused(model(pb().msg(1, node("C", null).msg(5, pb().msg(22, pb().msg(1, bad))))), "plain file name");
        refused(model(pb().msg(1, node("C", null).msg(5, pb().msg(23, pb().msg(1, bad))))), "plain file name");
        var inBody = pb().msg(5, bad);
        refused(model(pb().msg(1, node("If", null).msg(5, pb().msg(6, inBody)))), "plain file name");     // g
        refused(model(pb().msg(1, node("Loop", null).msg(5, pb().msg(11, inBody)))), "plain file name");  // graphs
        var fn = pb().str(1, "F").str(10, "f").msg(11, pb().msg(5, bad));
        refused(model(pb()).msg(25, fn), "plain file name");                                       // function default
    }

    @Test
    void aSingleTensorFieldGivenTwiceIsRefusedNotMerged() {
        // Each passes on its own; merged, as a parser would, the offset is the second's and the length the first's.
        var first = externalTensor("model.onnx_data", "0", "1000");
        var second = externalTensor("model.onnx_data", "1000", null);
        var twice = "a tensor field that onnx.proto has once";
        refused(model(pb().msg(1, node("Constant", null).msg(5, pb().msg(5, first).msg(5, second)))).build(),
                SIBLING, twice);                                                                   // t
        refused(model(pb().msg(15, pb().msg(1, first).msg(1, second))).build(), SIBLING, twice);   // sparse values
        refused(model(pb().msg(15, pb().msg(2, first).msg(2, second))).build(), SIBLING, twice);   // sparse indices
        var sparse = pb().msg(1, first);
        refused(model(pb().msg(1, node("C", null).msg(5, pb().msg(22, sparse).msg(22, sparse)))).build(),
                SIBLING, twice);                                                                   // sparse_tensor
        // The repeated fields are lists, not merged: each tensor stands alone.
        var list = pb().msg(1, node("C", null).msg(5, pb().msg(10, first).msg(10, second)));
        assertEquals(2, scan(model(list), SIBLING).external().size());
    }

    // ---- domains and the rest

    @Test
    void aCustomDomainInANodeAnOpsetOrASubgraph() {
        refused(model(pb().msg(1, node("Evil", "com.example.custom"))), "operator domain");
        refused(model(pb()).msg(8, opset("com.example.custom", 1)), "operator domain");
        var body = pb().msg(1, node("Evil", "com.example.custom"));
        refused(model(pb().msg(1, node("If", null).msg(5, pb().msg(6, body)))), "operator domain");
        var function = pb().str(1, "F").str(10, "f").msg(9, opset("com.example.custom", 1));
        refused(model(pb()).msg(25, function), "operator domain");                                  // a function's opset
    }

    @Test
    void trainingInformationAndANewerIrVersion() {
        refused(model(pb()).msg(20, pb()), "training information");
        refused(pb().varint(1, OnnxScan.MAX_IR_VERSION + 1), "IR version");
        refused(pb().varint(1, -1), "IR version");
    }

    @Test
    void malformedBytes() {
        var p = OnnxScan.Policy.standard();
        refused(new byte[] {(byte) 0x80}, p, "malformed");                                    // a varint cut short
        refused(new byte[] {0x08, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0x01}, p, "malformed");  // over 10 bytes
        refused(new byte[] {0x08, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0x7f}, p, "malformed");    // over 64 bits
        refused(new byte[] {0x3a, 0x05, 0x0a}, p, "malformed");                               // a length past the end
        refused(new byte[] {0x3a, -1, -1, -1, -1, 0x0f}, p, "malformed");                     // a huge length
        refused(new byte[] {0x0b}, p, "malformed");                                           // a group (wire type 3)
        refused(new byte[] {0x0c}, p, "malformed");                                           // wire type 4
        refused(new byte[] {0x0e, 0x00}, p, "malformed");                                     // wire type 6
        refused(new byte[] {0x00, 0x00}, p, "malformed");                                     // field 0
        refused(new byte[] {0x39, 0, 0, 0, 0, 0, 0, 0, 0}, p, "malformed");                   // graph as fixed64
        refused(new byte[] {0x09, 0, 0}, p, "malformed");                                     // a fixed64 cut short
        refused(new byte[] {0x0a, 0x00}, p, "malformed");                                     // ir_version as bytes
        refused(model(pb().msg(1, pb().bytes(4, new byte[] {(byte) 0xc3, 0x28}))).build(), p, "UTF-8");
        refused(model(pb().msg(1, pb().str(4, "x".repeat(4097)))).build(), p, "longer than");
    }

    @Test
    void theFieldCapRefusesRatherThanTruncates() {
        var graph = pb();
        for (int i = 0; i < 50; i++) graph.msg(1, node("Relu", null));
        var small = new OnnxScan.Policy(OnnxScan.RUNTIME_DOMAINS, Map.of(), 16, 100);
        refused(model(graph).build(), small, "more fields");
        assertFalse(scan(model(graph)).opTypes().isEmpty());
    }

    @Test
    void aPolicyTakesOnlyPlainSiblingNames() {
        assertThrows(IllegalArgumentException.class,
                () -> OnnxScan.Policy.standard().withSiblings(Map.of("../x", 1L)));
        assertThrows(IllegalArgumentException.class,
                () -> OnnxScan.Policy.standard().withSiblings(Map.of("x", -1L)));
        assertThrows(IllegalArgumentException.class,
                () -> new OnnxScan.Policy(OnnxScan.RUNTIME_DOMAINS, Map.of(), -1, 100));
        assertThrows(IllegalArgumentException.class,
                () -> new OnnxScan.Policy(OnnxScan.RUNTIME_DOMAINS, Map.of(), 16, 0));
    }
}
