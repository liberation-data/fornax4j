package org.fornax4j.api.internal;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The one Json's writer and its depth limit (its parser has fornax-core's JsonTest, through the class it keeps). */
class JsonTest {

    @Test
    void writesEveryShapeTheModulesPutInAReply() {
        assertEquals("{\"a\":[1,null,null],\"b\":[0.5,null],\"c\":{\"x\":1},\"d\":[\"s\"],\"e\":\"x\"}",
                Json.write(Json.obj("a", List.of(1, Double.NaN, Float.POSITIVE_INFINITY), "b", new float[] {0.5f, Float.NaN},
                        "c", new Json.Raw("{\"x\":1}"), "d", Set.of("s"), "e", new StringBuilder("x"))));
        assertEquals("\"\\u0001\\n\\\"\"", Json.write("\u0001\n\""));
    }

    @Test
    void refusesInputNestedPastTheLimit() {
        String deepest = "[".repeat(Json.MAX_DEPTH) + "]".repeat(Json.MAX_DEPTH);
        assertNotNull(Json.parse(deepest));
        String over = "[".repeat(Json.MAX_DEPTH + 1) + "]".repeat(Json.MAX_DEPTH + 1);
        var e = assertThrows(IllegalArgumentException.class, () -> Json.parse(over));
        assertTrue(e.getMessage().contains("nested more than " + Json.MAX_DEPTH), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\":".repeat(100_000)));   // no StackOverflowError
    }

    @Test
    void readsShapesLeniently() {
        assertNull(Json.map(List.of()));
        assertNull(Json.list(Json.obj()));
        assertEquals(List.of(1L), Json.list(Json.parse("[1]")));
    }
}
