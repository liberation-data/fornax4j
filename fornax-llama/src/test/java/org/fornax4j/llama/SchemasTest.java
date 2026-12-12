package org.fornax4j.llama;

import org.junit.jupiter.api.Test;
import org.fornax4j.Json;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class SchemasTest {
    /** An object schema with n string properties, the first `required` of them required. */
    static String object(int n, int required) {
        String props = IntStream.range(0, n).mapToObj(i -> "\"p" + i + "\": {\"type\": \"string\"}").collect(Collectors.joining(", "));
        String req = IntStream.range(0, required).mapToObj(i -> "\"p" + i + "\"").collect(Collectors.joining(", "));
        return "{\"type\": \"object\", \"properties\": {" + props + "}, \"required\": [" + req + "]}";
    }

    @Test void countsTheOptionalPropertiesOfTheWorstObjectAnywhere() {
        assertEquals(0, Schemas.mostOptionalProperties(Json.parse("{\"type\": \"string\"}")));
        assertEquals(3, Schemas.mostOptionalProperties(Json.parse(object(5, 2))));
        assertEquals(0, Schemas.mostOptionalProperties(Json.parse(object(5, 5))));
        // nested, in a list, in a request: the worst one counts
        String request = "{\"messages\": [], \"tools\": [{\"type\": \"function\", \"function\": {\"name\": \"f\", \"parameters\": "
                + "{\"type\": \"object\", \"properties\": {\"inner\": " + object(40, 0) + "}}}}], \"json_schema\": " + object(7, 0) + "}";
        assertEquals(40, Schemas.mostOptionalProperties(Json.parse(request)));
    }

    @Test void additionalPropertiesCountsAsOneMoreUnlessFalse() {
        String two = "{\"type\": \"object\", \"properties\": {\"a\": {}, \"b\": {}}";
        assertEquals(3, Schemas.mostOptionalProperties(Json.parse(two + ", \"additionalProperties\": true}")));
        assertEquals(3, Schemas.mostOptionalProperties(Json.parse(two + ", \"additionalProperties\": {\"type\": \"number\"}}")));
        assertEquals(2, Schemas.mostOptionalProperties(Json.parse(two + ", \"additionalProperties\": false}")));
    }

    @Test void aRequiredNameThatIsntAPropertyOrIsListedTwiceDoesntCount() {
        String s = "{\"type\": \"object\", \"properties\": {\"a\": {}, \"b\": {}}, \"required\": [\"a\", \"a\", \"zzz\"]}";
        assertEquals(1, Schemas.mostOptionalProperties(Json.parse(s)));
    }

    @Test void refusesPastTheLimitAndSaysWhy() {
        Schemas.requireBuildable(Json.parse(object(Schemas.MAX_OPTIONAL_PROPERTIES, 0)), "x");
        Schemas.requireBuildable(Json.parse(object(5000, 5000)), "x");   // required properties don't chain
        var e = assertThrows(IllegalArgumentException.class,
                () -> Schemas.requireBuildable(Json.parse(object(Schemas.MAX_OPTIONAL_PROPERTIES + 1, 0)), "response_format"));
        assertTrue(e.getMessage().startsWith("response_format has an object with 257 optional properties"), e.getMessage());
        assertTrue(e.getMessage().contains("\"required\""), e.getMessage());
    }

    /** llama.cpp merges an allOf into one object: its anyOf alternatives' properties optional, its parts' required. */
    @Test void anAllOfIsOneObjectOfItsPartsProperties() {
        String two = "{\"allOf\": [{\"anyOf\": [" + object(200, 0) + ", " + object(200, 0) + "]}]}";
        assertEquals(400, Schemas.mostOptionalProperties(Json.parse(two)));
        // through a $ref, against the schema that holds it, though the request around it doesn't have the path
        String refs = "{\"messages\": [], \"json_schema\": {\"$defs\": {\"big\": " + object(200, 0) + "}, \"allOf\": [{\"anyOf\": "
                + "[{\"$ref\": \"#/$defs/big\"}, {\"$ref\": \"#/$defs/big\"}, {\"$ref\": \"#/$defs/big\"}]}]}}";
        assertEquals(600, Schemas.mostOptionalProperties(Json.parse(refs)));
        // a part's own properties are required, so they don't chain, and make an alternative's of that name required
        String part = "{\"allOf\": [" + object(200, 0) + ", {\"anyOf\": [" + object(200, 0) + ", " + object(200, 0) + "]}]}";
        assertEquals(200, Schemas.mostOptionalProperties(Json.parse(part)));   // each object on its own still counts
    }

    /** The text check skips parsing a request with no schema, but a key can be written with an escape. */
    @Test void anEscapedPropertiesKeyIsStillChecked() {
        String escaped = object(300, 0).replace("\"properties\"", "\"propert\\u0069es\"");
        assertEquals("properties", ((java.util.Map<?, ?>) Json.parse(escaped)).keySet().toArray()[1]);
        assertThrows(IllegalArgumentException.class, () -> Schemas.requireBuildableJson("{\"json_schema\": " + escaped + "}", "x"));
        Schemas.requireBuildableJson("{\"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}", "x");
    }

    /** Only json_schema and tools become grammars: an object elsewhere (a message's, say) isn't one, and the error names which. */
    @Test void onlyTheRequestsSchemasAreChecked() {
        Schemas.requireBuildableJson("{\"messages\": [{\"role\": \"user\", \"content\": \"hi\", \"x\": " + object(300, 0) + "}]}", "x");
        var e = assertThrows(IllegalArgumentException.class, () -> Schemas.requireBuildableJson("{\"messages\": [], \"tools\": "
                + "[{\"type\": \"function\", \"function\": {\"name\": \"f\", \"parameters\": " + object(300, 0) + "}}]}", "the request"));
        assertTrue(e.getMessage().startsWith("tools has an object with 300 optional properties"), e.getMessage());
    }

    @Test void aDeeplyNestedDocumentDoesntOverflowTheWalk() {
        Object deep = Json.parse(object(3, 0));
        for (int i = 0; i < 100_000; i++) deep = java.util.Map.of("items", deep);
        assertEquals(3, Schemas.mostOptionalProperties(deep));
    }

    /** A schema whose object properties nest levels deep: {"type": "object", "properties": {"a": {...}}}. */
    static String nested(int levels) {
        String s = "{\"type\": \"string\"}";
        for (int i = 0; i < levels; i++) s = "{\"type\": \"object\", \"properties\": {\"a\": " + s + "}}";
        return s;
    }

    @Test void depthCountsBracketsButNotThoseInStrings() {
        assertEquals(0, Schemas.depth("\"x\""));
        assertEquals(2, Schemas.depth("{\"a\": [1, 2]}"));
        assertEquals(1, Schemas.depth("{\"a\": \"[[{{\\\"]]\"}"));   // brackets, and an escaped quote, in a string
    }

    @Test void aRequestNestedTooDeeplyIsRefusedWithoutParsingIt() {
        Schemas.requireBuildableJson("{\"json_schema\": " + nested(63) + "}", "x");   // 128 levels: llama.cpp's to judge
        // a level more, a schema to parse and check is past the parser's limit (Json.MAX_DEPTH), short of Schemas.MAX_DEPTH
        var parsed = assertThrows(IllegalArgumentException.class, () -> Schemas.requireBuildableJson("{\"json_schema\": " + nested(64) + "}", "the request"));
        assertEquals("the request is nested more than 128 levels deep", parsed.getMessage());
        Schemas.requireBuildableJson("[".repeat(200) + "]".repeat(200), "x");   // nothing to parse: up to Schemas.MAX_DEPTH
        String deep = "[".repeat(100_000) + "]".repeat(100_000);   // would overflow a recursive parser
        var e = assertThrows(IllegalArgumentException.class, () -> Schemas.requireBuildableJson(deep, "the request"));
        assertEquals("the request is nested more than " + Schemas.MAX_DEPTH + " levels deep", e.getMessage());
    }

    // ---- patterns: what they cost, with no grammar run ----

    static String pattern(String p) { return "{\"type\": \"string\", \"pattern\": \"" + p.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}"; }

    @Test void aRepetitionInsideAnotherMultiplies() {
        assertEquals(2500, Patterns.cost("^(x{0,50}){0,50}$"));
        assertEquals(125_000, Patterns.cost("^((x{0,50}){0,50}){0,50}$"));
        assertEquals(2500, Patterns.cost("^(?:x{0,50}){0,50}$"));
        assertEquals(2500, Patterns.cost("^(x{0,50}){50}$"), "the outer count can't be told from the length");
        assertEquals(1300, Patterns.cost("^(a?b?c?d?e?f?g?h?i?j?k?l?m?n?o?p?q?r?s?t?u?v?w?x?y?z?){0,50}$"));
        assertEquals(2500, Patterns.cost("^(x{0,50}|y){0,49}$") + 1, "50 of one and 1 of the other, 49 times, and one");
        assertEquals(64, Patterns.cost("^(((((a?)?){0,2}){0,4}){0,8})$"));
        assertTrue(Patterns.cost("^((x*){0,50}){0,50}$") >= 2500);
        assertEquals(Patterns.MOST, Patterns.cost("^" + "(".repeat(50_000) + "x" + "{0,9})".repeat(50_000) + "$"), "and no recursion");
        assertEquals(Patterns.MOST, Patterns.cost("^((x{0,99999999999999999999}){0,9999999999}){0,9}$"));
    }

    @Test void whatHasOneLengthDoesnt() {
        assertEquals(2, Patterns.cost("^x{0,2000}$"));
        assertEquals(2, Patterns.cost("^[^\\]a-z]*$"));
        assertTrue(Patterns.cost("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}$") < 5);
        assertTrue(Patterns.cost("^([0-9a-f]{2}:){5}[0-9a-f]{2}$") < 5);
        assertTrue(Patterns.cost("^[0-9a-f]{8}-([0-9a-f]{4}-){3}[0-9a-f]{12}$") < 5);
        assertEquals(0, Patterns.cost("(x{0,50}){0,50}"), "llama.cpp takes it for any string");
        assertEquals(0, Patterns.cost("^"));
        assertEquals(0, Patterns.cost("^$"));
    }

    @Test void whatFollowsAVaryingLengthAdds() {
        assertEquals(102, Patterns.cost("^x{0,50}y{0,100}$"));
        assertEquals(3, Patterns.cost("^(a|b|c)$"));
    }

    @Test void whatVariesInLengthIsFollowedEverywhere() {
        assertEquals(150, Patterns.cost("^(a|bb){50}$"));
        assertEquals(100, Patterns.cost("^(xy?){50}$"));
        assertEquals(9, Patterns.cost("^(x{0,9})*$"), "a loop's rounds are one place");
        assertEquals(200, Patterns.cost("^(x{0,50}){3,}$"), "the three and the loop");
        assertEquals(1, Patterns.cost("^[\\](x{0,50}){0,50}]$"), "a class's own characters");
        assertEquals(2, Patterns.cost("^\\({0,50}$"));
        assertEquals(2500, Patterns.cost("^)(x{0,50}){0,50}$"));
        assertEquals(0, Patterns.cost("^(x{0,50}){0,50}"));
        assertEquals(0, Patterns.cost("(x{0,50}){0,50}$"));
    }

    /** What is no pattern to llama.cpp is counted, or 0, and never an exception. */
    @Test void aPatternOfAnyShapeHasACost() {
        for (String p : new String[] {"^)$", "^($", "^[$", "^{$", "^{}$", "^x{,}$", "^x{,5}$", "^x{a,b}$", "^x{1,2,3}$", "^x{-1}$", "^*$", "^|$", "^\\$", "^(?=a)$",
                "^x{ 5 }$", "^x{5,2}$", "^]$", "^x{2}{3}$", "$", "^^$$"})
            assertTrue(Patterns.cost(p) >= 0, p);
        assertEquals(2500, Patterns.cost("^((x{,50}){,50}$"));
        assertEquals(11, Patterns.cost("^x{0,3}(y{0,9}$"), "a group that never closes");
        assertEquals(2500, Patterns.cost("^(x{0, 50}){0,+50z}$"));
    }

    @Test void realPatternsPass() {
        for (String p : new String[] {"^([a-z0-9-]{1,63}\\.){0,8}[a-z]{2,24}$", "^[a-zA-Z0-9._%+-]{1,64}@([a-zA-Z0-9-]{1,63}\\.){1,4}[a-zA-Z]{2,24}$",
                "^#[0-9a-fA-F]{6}$", "^[A-Z]{2}[0-9]{2}([A-Z0-9]{4}){2,7}[A-Z0-9]{1,3}$", "^(\\+[0-9]{1,3} )?[0-9]{3,4}( [0-9]{3,4}){1,3}$", "^.{1,2000}$",
                "^(a|an|the) .{1,500}$", "^([01]?[0-9]|2[0-3]):[0-5][0-9]$"})
            Schemas.requireBuildable(Json.parse(pattern(p)), "x");
    }

    @Test void refusesAPatternPastTheLimitWhereverItIs() {
        String bad = pattern("^(x{0,50}){0,50}$");
        for (String s : new String[] {bad, "{\"type\": \"object\", \"properties\": {\"a\": " + bad + "}}", "{\"items\": " + bad + "}", "{\"prefixItems\": [{}, " + bad + "]}",
                "{\"additionalProperties\": " + bad + "}", "{\"anyOf\": [{}, " + bad + "]}", "{\"$defs\": {\"d\": " + bad + "}, \"$ref\": \"#/$defs/d\"}",
                "{\"properties\": {\"default\": " + bad + ", \"pattern\": {\"type\": \"string\"}}}"}) {
            var e = assertThrows(IllegalArgumentException.class, () -> Schemas.requireBuildable(Json.parse(s), "response_format"), s);
            assertTrue(e.getMessage().startsWith("response_format has a \"pattern\""), e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> Schemas.requireBuildableJson("{\"json_schema\": " + s + "}", "x"), s);
            assertThrows(IllegalArgumentException.class, () -> Schemas.requireBuildableJson(
                    "{\"tools\": [{\"type\": \"function\", \"function\": {\"name\": \"f\", \"parameters\": " + s + "}}]}", "x"), s);
        }
        Schemas.requireBuildable(Json.parse("{\"enum\": [" + bad + "]}"), "x");   // a value, not a schema
        assertThrows(IllegalArgumentException.class, () -> Schemas.requireBuildableJson("{\"json_schema\": {\"p\\u0061ttern\": \"^(x{0,50}){0,50}$\"}}", "x"));
    }

    @Test void alternativesAddAndAReferenceIsWhatItIsTo() {
        String d = pattern("^(x{0,20}){0,20}$");   // 400
        assertEquals(400, Schemas.patternCost(Json.parse("{\"properties\": {\"a\": " + d + ", \"b\": " + d + "}}")));
        assertEquals(800, Schemas.patternCost(Json.parse("{\"anyOf\": [" + d + ", " + d + "]}")));
        assertEquals(1200, Schemas.patternCost(Json.parse("{\"oneOf\": [{\"anyOf\": [" + d + ", " + d + "]}, " + d + "]}")));
        String ref = "{\"$ref\": \"#/$defs/d\"}";
        assertEquals(1200, Schemas.patternCost(Json.parse("{\"$defs\": {\"d\": " + d + "}, \"anyOf\": [" + ref + "," + ref + "," + ref + "]}")));
        // one that holds itself
        assertEquals(400, Schemas.patternCost(Json.parse("{\"$defs\": {\"n\": {\"properties\": {\"next\": {\"$ref\": \"#/$defs/n\"}, \"v\": " + d + "}}}, \"$ref\": \"#/$defs/n\"}")));
        // references that double: each is worked out once
        StringBuilder defs = new StringBuilder("\"d0\": " + d);
        for (int i = 1; i <= 60; i++) defs.append(", \"d").append(i).append("\": {\"anyOf\": [{\"$ref\": \"#/$defs/d").append(i - 1).append("\"}, {\"$ref\": \"#/$defs/d").append(i - 1).append("\"}]}");
        assertEquals(Patterns.MOST, Schemas.patternCost(Json.parse("{\"$defs\": {" + defs + "}, \"$ref\": \"#/$defs/d60\"}")));
        // a chain of references longer than can be followed is refused, not overflowed
        StringBuilder chain = new StringBuilder("\"d0\": " + d);
        for (int i = 1; i <= 5000; i++) chain.append(", \"d").append(i).append("\": {\"$ref\": \"#/$defs/d").append(i - 1).append("\"}");
        assertEquals(Patterns.MOST, Schemas.patternCost(Json.parse("{\"$ref\": \"#/$defs/d5000\", \"$defs\": {" + chain + "}}")));
    }
}
