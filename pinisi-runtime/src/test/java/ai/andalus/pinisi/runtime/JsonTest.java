package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.runtime.Json.JsonException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class JsonTest {
    @Test void parsesEveryValueType() {
        var parsed = Json.parseObject("""
                {"s":"text","i":42,"neg":-7,"d":1.5,"e":2e3,"t":true,"f":false,"n":null,"a":[1,"x",[]],"o":{"k":"v"}}""");
        assertEquals("text", parsed.get("s"));
        assertEquals(42L, parsed.get("i"));
        assertEquals(-7L, parsed.get("neg"));
        assertEquals(1.5, parsed.get("d"));
        assertEquals(2000.0, parsed.get("e"));
        assertEquals(Boolean.TRUE, parsed.get("t"));
        assertEquals(Boolean.FALSE, parsed.get("f"));
        assertTrue(parsed.containsKey("n"));
        assertNull(parsed.get("n"));
        assertEquals(List.of(1L, "x", List.of()), parsed.get("a"));
        assertEquals(Map.of("k", "v"), parsed.get("o"));
        assertEquals(List.of("s", "i", "neg", "d", "e", "t", "f", "n", "a", "o"), List.copyOf(parsed.keySet()), "key order is preserved");
    }

    @Test void decodesEscapesAndSurrogatePairs() {
        assertEquals("a\"b\\c/d\b\f\n\r\t\u00e9\u4e2d\ud83d\ude00", Json.parse("\"a\\\"b\\\\c\\/d\\b\\f\\n\\r\\t\\u00e9\\u4e2d\\ud83d\\ude00\""));
        assertEquals("\ud83d\ude00", Json.parse("\"\ud83d\ude00\""), "raw non-BMP characters are fine");
    }

    @Test void rejectsEverythingThatIsNotStrictJson() {
        for (String bad : List.of(
                "", "   ", "{", "}", "[1,]", "{\"a\":1,}", "[1 2]", "{\"a\" 1}", "{a:1}", "{'a':1}", "'x'", "nul", "tru", "True",
                "01", "-", "+1", "1.", ".5", "1e", "1e+", "0x10", "NaN", "Infinity", "-Infinity", "[NaN]",
                "\"unterminated", "\"bad\\escape\"", "\"\\u12\"", "\"\\uZZZZ\"", "\"raw\ttab\"", "\"raw\nnewline\"",
                "\"\\ud83d\"", "\"\\ude00\"", "\"\\ud83dx\"",
                "{\"a\":1}{\"b\":2}", "1 2", "[] x", "// c\n1", "/* c */1", "{\"a\":1 // c\n}",
                "99999999999999999999", "1e999", "{\"a\":1,\"a\":2}")) {
            assertThrows(JsonException.class, () -> Json.parse(bad), "should reject: " + bad.replace("\n", "\\n").replace("\t", "\\t"));
        }
    }

    @Test void nestingIsCappedWithoutOverflowingTheStack() {
        assertDoesNotThrow(() -> Json.parse("[".repeat(Json.MAX_DEPTH) + "]".repeat(Json.MAX_DEPTH)));
        assertThrows(JsonException.class, () -> Json.parse("[".repeat(Json.MAX_DEPTH + 2) + "]".repeat(Json.MAX_DEPTH + 2)));
        assertThrows(JsonException.class, () -> Json.parse("[".repeat(500_000)), "a hostile 500k-deep input must fail fast, not blow the stack");
        assertThrows(JsonException.class, () -> Json.parse("{\"a\":".repeat(500_000)));
    }

    @Test void topLevelObjectIsRequiredWhereAskedFor() {
        assertThrows(JsonException.class, () -> Json.parseObject("[1]"));
        assertThrows(JsonException.class, () -> Json.parseObject("\"x\""));
        assertThrows(JsonException.class, () -> Json.parseObject("null"));
    }

    @Test void writesCompactAndPrettyAndBothParseBackToTheSameValue() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("name", "caf\u00e9 \"quoted\" \\ back\nline\ttab \u0001 \u2028");
        value.put("n", 12L);
        value.put("d", 0.25);
        value.put("flag", true);
        value.put("none", null);
        value.put("list", List.of(1, "two", Map.of("k", List.of())));
        value.put("empty", Map.of());
        String compact = Json.write(value);
        assertFalse(compact.contains("\n"), "control characters must be escaped, never raw");
        assertFalse(compact.contains("\u2028"));
        assertEquals(Json.parse(compact), Json.parse(Json.writePretty(value)));
        Map<String, Object> back = Json.parseObject(compact);
        assertEquals(value.get("name"), back.get("name"));
        assertEquals(12L, back.get("n"));
        assertEquals(List.of(1L, "two", Map.of("k", List.of())), back.get("list"));
    }

    @Test void writingRefusesWhatJsonCannotRepresent() {
        assertThrows(IllegalArgumentException.class, () -> Json.write(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> Json.write(Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> Json.write(new Object()));
        assertThrows(IllegalArgumentException.class, () -> Json.write(Map.of(1, "non-string key")));
    }

    @Test void randomStructuresSurviveARoundTrip() {
        Random random = new Random(2026);
        for (int trial = 0; trial < 500; trial++) {
            Object value = randomValue(random, 0);
            assertEquals(normalize(value), Json.parse(Json.write(value)), "trial " + trial);
            assertEquals(normalize(value), Json.parse(Json.writePretty(value)), "pretty trial " + trial);
        }
    }

    @Test void mutatedDocumentsOnlyEverFailWithTheTypedException() {
        String base = Json.write(Map.of("a", List.of(1, 2.5, "x\u00e9\ud83d\ude00", true, false), "b", Map.of("c", "d\n")));
        Random random = new Random(77);
        int parsed = 0, rejected = 0;
        for (int trial = 0; trial < 20_000; trial++) {
            StringBuilder mutated = new StringBuilder(base);
            for (int i = 0, edits = 1 + random.nextInt(4); i < edits && mutated.length() > 0; i++) {
                int at = random.nextInt(mutated.length());
                switch (random.nextInt(3)) {
                    case 0 -> mutated.setCharAt(at, (char) random.nextInt(0x250));
                    case 1 -> mutated.deleteCharAt(at);
                    default -> { String junk = "{}[]\",:\\ \n-.e0u"; mutated.insert(at, junk.charAt(random.nextInt(junk.length()))); }
                }
            }
            try {
                Json.parse(mutated.toString());
                parsed++;
            } catch (JsonException expected) {
                rejected++;
            }
        }
        assertEquals(20_000, parsed + rejected);
        assertTrue(rejected > 1000 && parsed > 0, "fuzzing should hit both outcomes: " + parsed + " parsed, " + rejected + " rejected");
    }

    @Test void fieldAccessorsGiveTypedErrorsNamingTheField() {
        var object = Json.parseObject("{\"s\":\"x\",\"blank\":\" \",\"n\":5,\"big\":500,\"o\":{\"k\":\"v\"},\"m\":{\"k\":1},\"l\":[\"a\"],\"bad\":[1]}");
        assertEquals("x", Json.requireString(object, "s"));
        assertEquals("fallback", Json.optionalString(object, "missing", "fallback"));
        assertEquals(5L, Json.requireLong(object, "n"));
        assertEquals(5, Json.optionalInt(object, "n", 1, 1, 10));
        assertEquals(1, Json.optionalInt(object, "missing", 1, 1, 10));
        assertEquals(Map.of("k", "v"), Json.optionalStringMap(object, "o"));
        assertEquals(List.of("a"), Json.optionalStringList(object, "l"));
        assertNull(Json.optionalStringList(object, "missing"));
        assertTrue(assertThrows(JsonException.class, () -> Json.requireString(object, "blank")).getMessage().contains("\"blank\""));
        assertTrue(assertThrows(JsonException.class, () -> Json.requireString(object, "n")).getMessage().contains("\"n\""));
        assertTrue(assertThrows(JsonException.class, () -> Json.optionalInt(object, "big", 1, 1, 10)).getMessage().contains("between 1 and 10"));
        assertTrue(assertThrows(JsonException.class, () -> Json.optionalStringMap(object, "m")).getMessage().contains("m.k"));
        assertThrows(JsonException.class, () -> Json.optionalStringList(object, "bad"));
        assertThrows(JsonException.class, () -> Json.requireObject(object, "s"));
    }

    private static Object randomValue(Random random, int depth) {
        int kind = random.nextInt(depth > 3 ? 5 : 7);
        return switch (kind) {
            case 0 -> null;
            case 1 -> random.nextBoolean();
            case 2 -> random.nextLong() / (1 + random.nextInt(1000));
            case 3 -> Math.round(random.nextDouble() * 1e6) / 1e3;
            case 4 -> randomString(random);
            case 5 -> { List<Object> list = new ArrayList<>(); for (int i = random.nextInt(4); i > 0; i--) list.add(randomValue(random, depth + 1)); yield list; }
            default -> { Map<String, Object> map = new LinkedHashMap<>(); for (int i = random.nextInt(4); i > 0; i--) map.put("k" + i + randomString(random), randomValue(random, depth + 1)); yield map; }
        };
    }

    private static String randomString(Random random) {
        String alphabet = "abcXYZ \"\\/\n\t\u0001\u00e9\u4e2d\u2028";
        StringBuilder s = new StringBuilder();
        for (int i = random.nextInt(8); i > 0; i--) s.append(alphabet.charAt(random.nextInt(alphabet.length())));
        if (random.nextInt(5) == 0) s.appendCodePoint(0x1F600);
        return s.toString();
    }

    /** What parsing should give back: integers become Long, everything else is unchanged. */
    private static Object normalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put((String) k, normalize(v)));
            return out;
        }
        if (value instanceof List<?> list) return list.stream().map(JsonTest::normalize).toList();
        if (value instanceof Integer i) return (long) i;
        return value;
    }
}
