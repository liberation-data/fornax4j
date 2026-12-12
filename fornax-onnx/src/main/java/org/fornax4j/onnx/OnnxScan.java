package org.fornax4j.onnx;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Reads an ONNX file's protobuf just far enough to decide whether a runtime may load it, before any runtime parses it.
 *
 * <p>It is a gate, not a parser: it walks the wire format and descends only into the fields that can name data
 * outside the file or an operator domain (field numbers from onnx.proto at onnx v1.23.2), and skips everything else
 * by its wire type and length. Graph semantics, shapes and attributes are left to the runtime.
 *
 * <p>It refuses:
 * <ul>
 *   <li>a tensor whose data is outside the file, unless its location is a plain file name the {@link Policy} pins,
 *       with its offset and length inside that file's pinned size;</li>
 *   <li>a node or opset in a domain the policy doesn't allow, other than a model-local function's own domain;</li>
 *   <li>training information (Fornax only runs inference), and an IR version newer than this scan knows;</li>
 *   <li>malformed bytes: a varint over 10 bytes, a length past its enclosing message, a group or reserved wire type,
 *       a known field with the wrong wire type, a string that isn't UTF-8, a single tensor field given twice
 *       (which a parser would merge, past the checks on each);</li>
 *   <li>a file over the policy's caps: subgraph depth, or the number of fields read.</li>
 * </ul>
 * Over a cap is a refusal, never a truncation. Nothing is allocated from a length read from the file.
 */
public final class OnnxScan {

    /** The highest IR version this scan was written for: onnx.proto's {@code IR_VERSION} at onnx v1.23.2. */
    public static final long MAX_IR_VERSION = 14;

    /** Operator domains ONNX Runtime ships: the standard ones, and its contrib ops that quantised exports use. */
    public static final Set<String> RUNTIME_DOMAINS = Set.of("", "ai.onnx", "ai.onnx.ml", "com.microsoft");

    private static final int MAX_STRING_BYTES = 4096;

    /**
     * What a model may refer to.
     *
     * @param domains   operator domains allowed, besides a model-local function's own
     * @param siblings  files the model may keep tensor data in: plain file name to its pinned size in bytes
     * @param maxDepth  how deeply subgraphs (If, Loop, Scan bodies) may nest; the main graph is depth 0
     * @param maxFields how many protobuf fields the scan reads in all before it refuses the file
     */
    public record Policy(Set<String> domains, Map<String, Long> siblings, int maxDepth, long maxFields) {
        public Policy {
            domains = Set.copyOf(domains);
            siblings = Map.copyOf(siblings);
            for (var e : siblings.entrySet()) {
                if (!plainName(e.getKey())) throw new IllegalArgumentException("a sibling must be a plain file name");
                if (e.getValue() < 0) throw new IllegalArgumentException("a sibling's size can't be negative");
            }
            if (maxDepth < 0 || maxFields < 1) throw new IllegalArgumentException("limits must be positive");
        }

        /** ONNX Runtime's domains, no external data, 16 levels of subgraphs, a million fields. */
        public static Policy standard() {
            return new Policy(RUNTIME_DOMAINS, Map.of(), 16, 1_000_000);
        }

        /** The same policy, letting tensors keep their data in these pinned files. */
        public Policy withSiblings(Map<String, Long> siblings) {
            return new Policy(domains, siblings, maxDepth, maxFields);
        }
    }

    /** One tensor whose data is in a sibling file. {@code length} is -1 when the file gives none (to the end). */
    public record ExternalRef(String location, long offset, long length) {}

    /**
     * What the scan saw.
     *
     * @param irVersion the model's IR version (0 if absent)
     * @param opsets    each imported domain to its opset version
     * @param opTypes   each domain to the operator types its nodes use, functions and subgraphs included
     * @param external  every tensor that keeps its data in a sibling file
     * @param depth     the deepest subgraph nesting seen
     */
    public record Report(long irVersion, Map<String, Long> opsets, Map<String, Set<String>> opTypes,
                         List<ExternalRef> external, int depth) {}

    private final Policy policy;
    private long fields;
    private long irVersion;
    private final Map<String, Long> opsets = new TreeMap<>();
    private final Map<String, Set<String>> opTypes = new TreeMap<>();
    private final Set<String> functionDomains = new HashSet<>();
    private final Set<String> opsetDomains = new HashSet<>();
    private final List<ExternalRef> external = new ArrayList<>();
    private int depth;

    private OnnxScan(Policy policy) {
        this.policy = policy;
    }

    /**
     * Scans a whole ONNX file. The buffer's position and limit are left as they were.
     *
     * @throws ModelRefused if the model breaks a rule above
     */
    public static Report scan(ByteBuffer model, Policy policy) {
        var scan = new OnnxScan(policy);
        scan.model(model.slice());
        return scan.report();
    }

    private Report report() {
        for (String d : opsetDomains) allowed(d);
        for (String d : opTypes.keySet()) allowed(d);
        var ops = new TreeMap<String, Set<String>>();
        opTypes.forEach((d, s) -> ops.put(d, Set.copyOf(s)));
        return new Report(irVersion, Map.copyOf(opsets), Map.copyOf(ops), List.copyOf(external), depth);
    }

    private void allowed(String domain) {
        if (!policy.domains().contains(domain) && !functionDomains.contains(domain)) {
            throw new ModelRefused("the model uses an operator domain that isn't allowed");
        }
    }

    // ---- messages, by onnx.proto's field numbers

    private void model(ByteBuffer in) {
        while (in.hasRemaining()) {
            int tag = tag(in);
            switch (tag >>> 3) {
                case 1 -> irVersion = varint(in, tag);                       // ir_version
                case 7 -> graph(message(in, tag), 0);                        // graph
                case 8 -> opset(message(in, tag));                           // opset_import
                case 25 -> function(message(in, tag));                       // functions
                case 20 -> throw new ModelRefused("the model has training information; Fornax only runs inference");
                default -> skip(in, tag);
            }
        }
        if (irVersion > MAX_IR_VERSION || irVersion < 0) {
            throw new ModelRefused("the model's IR version is newer than Fornax reads");
        }
    }

    private void opset(ByteBuffer in) {
        String domain = "";
        long version = 0;
        while (in.hasRemaining()) {
            int tag = tag(in);
            switch (tag >>> 3) {
                case 1 -> domain = string(in, tag);
                case 2 -> version = varint(in, tag);
                default -> skip(in, tag);
            }
        }
        opsetDomains.add(domain);
        opsets.merge(domain, version, Math::max);
    }

    private void graph(ByteBuffer in, int level) {
        if (level > policy.maxDepth()) throw new ModelRefused("the model's subgraphs nest too deeply");
        depth = Math.max(depth, level);
        while (in.hasRemaining()) {
            int tag = tag(in);
            switch (tag >>> 3) {
                case 1 -> node(message(in, tag), level);                     // node
                case 5 -> tensor(message(in, tag));                          // initializer
                case 15 -> sparse(message(in, tag));                         // sparse_initializer
                default -> skip(in, tag);
            }
        }
    }

    private void node(ByteBuffer in, int level) {
        String opType = "";
        String domain = "";
        while (in.hasRemaining()) {
            int tag = tag(in);
            switch (tag >>> 3) {
                case 4 -> opType = string(in, tag);                          // op_type
                case 7 -> domain = string(in, tag);                          // domain
                case 5 -> attribute(message(in, tag), level);                // attribute
                default -> skip(in, tag);
            }
        }
        opTypes.computeIfAbsent(domain, d -> new TreeSet<>()).add(opType);
    }

    private void attribute(ByteBuffer in, int level) {
        var once = new HashSet<Integer>();
        while (in.hasRemaining()) {
            int tag = tag(in);
            switch (tag >>> 3) {
                case 5 -> tensor(message(in, once(once, tag)));              // t
                case 10 -> tensor(message(in, tag));                         // tensors
                case 6, 11 -> graph(message(in, tag), level + 1);            // g, graphs
                case 22 -> sparse(message(in, once(once, tag)));             // sparse_tensor
                case 23 -> sparse(message(in, tag));                         // sparse_tensors
                default -> skip(in, tag);
            }
        }
    }

    private void function(ByteBuffer in) {
        while (in.hasRemaining()) {
            int tag = tag(in);
            switch (tag >>> 3) {
                case 10 -> functionDomains.add(string(in, tag));             // domain
                case 7 -> node(message(in, tag), 0);                         // node
                case 9 -> opset(message(in, tag));                           // opset_import
                case 11 -> attribute(message(in, tag), 0);                   // attribute_proto (defaults)
                default -> skip(in, tag);
            }
        }
    }

    private void sparse(ByteBuffer in) {
        var once = new HashSet<Integer>();
        while (in.hasRemaining()) {
            int tag = tag(in);
            switch (tag >>> 3) {
                case 1, 2 -> tensor(message(in, once(once, tag)));           // values, indices
                default -> skip(in, tag);
            }
        }
    }

    /**
     * Refuses a second occurrence of a field onnx.proto declares as one tensor. A parser merges a repeated message
     * field into one, its external data entries appended, so two tensors that each pass {@link #sibling} could become
     * one whose offset is the second's and length the first's, past the end of its file.
     */
    private static int once(Set<Integer> seen, int tag) {
        if (!seen.add(tag >>> 3)) throw new ModelRefused("the model repeats a tensor field that onnx.proto has once");
        return tag;
    }

    private void tensor(ByteBuffer in) {
        Map<String, String> entries = new HashMap<>();
        long dataLocation = 0;
        while (in.hasRemaining()) {
            int tag = tag(in);
            switch (tag >>> 3) {
                case 13 -> entry(message(in, tag), entries);                 // external_data
                case 14 -> dataLocation = varint(in, tag);                   // data_location (1 = EXTERNAL)
                default -> skip(in, tag);
            }
        }
        if (dataLocation == 0 && entries.isEmpty()) return;
        if (dataLocation != 1) throw new ModelRefused("a tensor's data location isn't one Fornax reads");
        external.add(sibling(entries));
    }

    private void entry(ByteBuffer in, Map<String, String> entries) {
        String key = null;
        String value = "";
        while (in.hasRemaining()) {
            int tag = tag(in);
            switch (tag >>> 3) {
                case 1 -> key = string(in, tag);
                case 2 -> value = string(in, tag);
                default -> skip(in, tag);
            }
        }
        if (key == null || entries.put(key, value) != null) {
            throw new ModelRefused("a tensor's external data entries are malformed");
        }
    }

    private ExternalRef sibling(Map<String, String> entries) {
        for (String key : entries.keySet()) {
            if (!Set.of("location", "offset", "length", "checksum").contains(key)) {
                throw new ModelRefused("a tensor's external data has a key Fornax doesn't read");
            }
        }
        String location = entries.get("location");
        if (location == null || !plainName(location)) {
            throw new ModelRefused("a tensor's data is outside the file, at a location that isn't a plain file name");
        }
        Long size = policy.siblings().get(location);
        if (size == null) throw new ModelRefused("a tensor's data is in a file the catalogue doesn't pin");
        long offset = number(entries.getOrDefault("offset", "0"));
        long length = entries.containsKey("length") ? number(entries.get("length")) : -1;
        long end = length < 0 ? offset : offset + length;
        if (offset > size || end > size || end < offset) {
            throw new ModelRefused("a tensor's data runs past the end of its file");
        }
        return new ExternalRef(location, offset, length);
    }

    /** A name with no directory in it: no separator, drive, parent, hidden or control character. */
    static boolean plainName(String name) {
        if (name.isEmpty() || name.length() > 255 || name.startsWith(".")) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == ':' || c < 0x20 || c == 0x7f) return false;
        }
        return true;
    }

    private static long number(String s) {
        if (s.isEmpty() || s.length() > 18) throw new ModelRefused("a tensor's external data has a bad offset or length");
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') {
                throw new ModelRefused("a tensor's external data has a bad offset or length");
            }
        }
        return Long.parseLong(s);
    }

    // ---- the wire format

    private int tag(ByteBuffer in) {
        if (++fields > policy.maxFields()) throw new ModelRefused("the model has more fields than Fornax reads");
        long tag = rawVarint(in);
        if (tag > Integer.MAX_VALUE || (tag >>> 3) == 0) throw new ModelRefused("the model's bytes are malformed");
        int wireType = (int) (tag & 7);
        if (wireType != 0 && wireType != 1 && wireType != 2 && wireType != 5) {
            throw new ModelRefused("the model's bytes are malformed");
        }
        return (int) tag;
    }

    private static long varint(ByteBuffer in, int tag) {
        if ((tag & 7) != 0) throw new ModelRefused("the model's bytes are malformed");
        return rawVarint(in);
    }

    private static long rawVarint(ByteBuffer in) {
        long value = 0;
        for (int shift = 0; shift < 70; shift += 7) {
            if (!in.hasRemaining()) throw new ModelRefused("the model's bytes are malformed");
            byte b = in.get();
            if (shift == 63 && (b & 0x7e) != 0) throw new ModelRefused("the model's bytes are malformed");
            value |= (long) (b & 0x7f) << shift;
            if (b >= 0) return value;
        }
        throw new ModelRefused("the model's bytes are malformed");
    }

    /** The next length-delimited field, as a view bounded by its length; {@code in} moves past it. */
    private static ByteBuffer message(ByteBuffer in, int tag) {
        if ((tag & 7) != 2) throw new ModelRefused("the model's bytes are malformed");
        long length = rawVarint(in);
        if (length < 0 || length > in.remaining()) throw new ModelRefused("the model's bytes are malformed");
        ByteBuffer view = in.slice(in.position(), (int) length);
        in.position(in.position() + (int) length);
        return view;
    }

    private static String string(ByteBuffer in, int tag) {
        ByteBuffer bytes = message(in, tag);
        if (bytes.remaining() > MAX_STRING_BYTES) throw new ModelRefused("the model has a name longer than Fornax reads");
        try {
            CharBuffer chars = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(bytes);
            return chars.toString();
        } catch (CharacterCodingException e) {
            throw new ModelRefused("the model has a name that isn't UTF-8");
        }
    }

    private static void skip(ByteBuffer in, int tag) {
        switch (tag & 7) {
            case 0 -> rawVarint(in);
            case 1 -> advance(in, 8);
            case 2 -> message(in, tag);
            case 5 -> advance(in, 4);
            default -> throw new ModelRefused("the model's bytes are malformed");
        }
    }

    private static void advance(ByteBuffer in, int n) {
        if (in.remaining() < n) throw new ModelRefused("the model's bytes are malformed");
        in.position(in.position() + n);
    }
}
