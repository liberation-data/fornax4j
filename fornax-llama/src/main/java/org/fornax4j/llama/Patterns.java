package org.fornax4j.llama;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * What a JSON schema's {@code pattern} costs as a grammar: at how many places in it the engine may have to be at once.
 * llama.cpp follows every one of them for each token of the vocabulary, so a pattern with nested repetition can cost far
 * more than its length suggests: the counts of the levels multiply. A repetition of one fixed length doesn't, nor does one
 * repetition by itself, however long.
 *
 * <p>It is an upper bound, worked out from the pattern's shape alone. What llama.cpp would refuse, or take for any string,
 * is counted too, so that the two needn't agree on what that is.
 */
final class Patterns {
    /** Enough to be refused, whatever it is compared with: costs stop here, and don't overflow. */
    static final long MOST = 1L << 40;

    /**
     * Part of a pattern. width: how many places, when it is known where it began. size: how many, when that isn't known.
     * length: how many characters it takes, or -1 when that varies.
     */
    private record Part(long width, long size, long length) {
        static final Part EMPTY = new Part(0, 0, 0), CHAR = new Part(1, 1, 1);

        Part then(Part next) {
            // once a part's length varies, where the next began isn't known
            long w = length >= 0 ? Math.max(width, next.width) : cap(width + next.size);
            return new Part(w, cap(size + next.size), length >= 0 && next.length >= 0 ? cap(length + next.length) : -1);
        }

        Part or(Part other) {
            return new Part(cap(width + other.width), cap(size + other.size), length == other.length ? length : -1);
        }

        /** max -1: no end. */
        Part times(long min, long max) {
            long n = max >= 0 ? Math.max(min, max) : min + 1;   // a loop's rounds are one place
            long w = length >= 0 || n <= 1 && max >= 0 ? cap(width + 1) : product(size, n);
            return new Part(w, product(size, n), length >= 0 && min == max ? product(length, n) : -1);
        }
    }

    private static long cap(long n) { return Math.min(n, MOST); }

    private static long product(long a, long b) { return a == 0 || b == 0 ? 0 : a > MOST / b ? MOST : a * b; }

    /** A group being read: its alternatives so far, the one being read, and that one's last part, which a repetition is of. */
    private static final class Group {
        Part alternatives;
        Part before = Part.EMPTY, last = Part.EMPTY;

        void add(Part p) { before = before.then(last); last = p; }

        void bar() { alternatives = whole(); before = last = Part.EMPTY; }

        Part whole() {
            Part p = before.then(last);
            return alternatives == null ? p : alternatives.or(p);
        }
    }

    /** The pattern's cost; 0 for one that isn't anchored at both ends, which llama.cpp takes for any string. */
    static long cost(String pattern) {
        if (pattern.length() < 2 || !pattern.startsWith("^") || !pattern.endsWith("$")) return 0;
        Deque<Group> open = new ArrayDeque<>();   // no recursion: a pattern may nest as deep as it is long
        Group g = new Group();
        for (int i = 1, end = pattern.length() - 1; i < end; i++) {
            switch (pattern.charAt(i)) {
                case '\\' -> { i++; g.add(Part.CHAR); }
                case '[' -> {
                    for (i++; i < end && pattern.charAt(i) != ']'; i++) if (pattern.charAt(i) == '\\') i++;
                    g.add(Part.CHAR);
                }
                case '(' -> { open.push(g); g = new Group(); if (pattern.startsWith("?:", i + 1)) i += 2; }
                case ')' -> {
                    if (open.isEmpty()) break;
                    Part p = g.whole();
                    g = open.pop();
                    g.add(p);
                }
                case '|' -> g.bar();
                case '*' -> g.last = g.last.times(0, -1);
                case '+' -> g.last = g.last.times(1, -1);
                case '?' -> g.last = g.last.times(0, 1);
                case '{' -> {
                    int close = pattern.indexOf('}', i);
                    if (close < 0 || close >= end) { g.add(Part.CHAR); break; }
                    String[] n = pattern.substring(i + 1, close).split(",", -1);
                    long min = number(n[0], 0);
                    g.last = g.last.times(min, n.length < 2 ? min : number(n[1], -1));
                    i = close;
                }
                default -> g.add(Part.CHAR);
            }
        }
        while (!open.isEmpty()) {   // one that never closes
            Part p = g.whole();
            g = open.pop();
            g.add(p);
        }
        return g.whole().width;
    }

    /** As std::stoi reads it: spaces, a sign, digits, and whatever follows them; otherwise, or past an int, or negative, none. */
    private static long number(String s, long none) {
        String t = s.strip();
        int i = t.startsWith("+") ? 1 : 0, from = i;
        while (i < t.length() && t.charAt(i) >= '0' && t.charAt(i) <= '9') i++;
        if (i == from) return none;
        return i - from > 10 ? MOST : Math.min(Long.parseLong(t.substring(from, i)), MOST);
    }

    private Patterns() {}
}
