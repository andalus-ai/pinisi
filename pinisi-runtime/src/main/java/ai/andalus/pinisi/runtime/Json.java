package ai.andalus.pinisi.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small, strict JSON codec for the runtime API (no third-party dependency).
 *
 * <p>Parsing is deliberately stricter than most libraries because it faces the network: no comments, no
 * trailing commas, no NaN/Infinity, no raw control characters in strings, no unpaired surrogates, duplicate
 * object keys are rejected (they are an ambiguity attack on validators), nesting is capped, and integers must
 * fit a {@code long}. Values map to {@code Map} (insertion-ordered), {@code List}, {@code String},
 * {@code Long}, {@code Double}, {@code Boolean} and {@code null}.</p>
 */
public final class Json {
    static final int MAX_DEPTH = 32;

    private Json() { }

    public static final class JsonException extends RuntimeException {
        public JsonException(String message) { super(message); }
    }

    public static Object parse(String text) {
        Parser parser = new Parser(text);
        parser.skipWhitespace();
        Object value = parser.value(0);
        parser.skipWhitespace();
        if (!parser.atEnd()) throw parser.error("Unexpected content after the JSON value");
        return value;
    }

    /** Parses a document whose top level must be an object. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object value = parse(text);
        if (!(value instanceof Map)) throw new JsonException("Expected a JSON object");
        return (Map<String, Object>) value;
    }

    // ---- field access with typed errors --------------------------------------------------------

    public static String requireString(Map<String, Object> object, String key) {
        Object value = object.get(key);
        if (!(value instanceof String text) || text.isBlank()) throw new JsonException("Field \"" + key + "\" must be a non-empty string");
        return text;
    }

    public static String optionalString(Map<String, Object> object, String key, String fallback) {
        Object value = object.get(key);
        if (value == null) return fallback;
        if (!(value instanceof String text)) throw new JsonException("Field \"" + key + "\" must be a string");
        return text;
    }

    public static long requireLong(Map<String, Object> object, String key) {
        Object value = object.get(key);
        if (!(value instanceof Long number)) throw new JsonException("Field \"" + key + "\" must be an integer");
        return number;
    }

    public static int optionalInt(Map<String, Object> object, String key, int fallback, int min, int max) {
        Object value = object.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Long number) || number < min || number > max) {
            throw new JsonException("Field \"" + key + "\" must be an integer between " + min + " and " + max);
        }
        return (int) (long) number;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> requireObject(Map<String, Object> object, String key) {
        Object value = object.get(key);
        if (!(value instanceof Map)) throw new JsonException("Field \"" + key + "\" must be an object");
        return (Map<String, Object>) value;
    }

    /** An optional object whose values must all be strings. */
    public static Map<String, String> optionalStringMap(Map<String, Object> object, String key) {
        Object value = object.get(key);
        if (value == null) return Map.of();
        if (!(value instanceof Map<?, ?> map)) throw new JsonException("Field \"" + key + "\" must be an object");
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getValue() instanceof String text)) {
                throw new JsonException("Field \"" + key + "." + entry.getKey() + "\" must be a string");
            }
            result.put((String) entry.getKey(), text);
        }
        return result;
    }

    public static List<String> optionalStringList(Map<String, Object> object, String key) {
        Object value = object.get(key);
        if (value == null) return null;
        if (!(value instanceof List<?> list)) throw new JsonException("Field \"" + key + "\" must be an array");
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String text)) throw new JsonException("Field \"" + key + "\" must contain only strings");
            result.add(text);
        }
        return result;
    }

    // ---- writing -------------------------------------------------------------------------------

    public static String write(Object value) {
        StringBuilder out = new StringBuilder();
        write(value, out, false, 0);
        return out.toString();
    }

    public static String writePretty(Object value) {
        StringBuilder out = new StringBuilder();
        write(value, out, true, 0);
        return out.toString();
    }

    private static void write(Object value, StringBuilder out, boolean pretty, int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("Value is nested too deeply");
        switch (value) {
            case null -> out.append("null");
            case String text -> writeString(text, out);
            case Boolean bool -> out.append(bool);
            case Long number -> out.append(number);
            case Integer number -> out.append(number);
            case Short number -> out.append(number);
            case Byte number -> out.append(number);
            case Double number -> writeDouble(number, out);
            case Float number -> writeDouble(number.doubleValue(), out);
            case Enum<?> constant -> writeString(constant.name(), out);
            case Map<?, ?> map -> {
                if (map.isEmpty()) { out.append("{}"); return; }
                out.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException("JSON object keys must be strings");
                    if (!first) out.append(',');
                    first = false;
                    newline(out, pretty, depth + 1);
                    writeString(key, out);
                    out.append(pretty ? ": " : ":");
                    write(entry.getValue(), out, pretty, depth + 1);
                }
                newline(out, pretty, depth);
                out.append('}');
            }
            case Iterable<?> items -> {
                var iterator = items.iterator();
                if (!iterator.hasNext()) { out.append("[]"); return; }
                out.append('[');
                boolean first = true;
                while (iterator.hasNext()) {
                    if (!first) out.append(',');
                    first = false;
                    newline(out, pretty, depth + 1);
                    write(iterator.next(), out, pretty, depth + 1);
                }
                newline(out, pretty, depth);
                out.append(']');
            }
            default -> throw new IllegalArgumentException("Cannot write " + value.getClass().getName() + " as JSON");
        }
    }

    private static void newline(StringBuilder out, boolean pretty, int depth) {
        if (!pretty) return;
        out.append('\n');
        for (int i = 0; i < depth; i++) out.append("  ");
    }

    private static void writeDouble(double number, StringBuilder out) {
        if (Double.isNaN(number) || Double.isInfinite(number)) throw new IllegalArgumentException("NaN and Infinity cannot be written as JSON");
        out.append(number);
    }

    private static void writeString(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    // Control characters, and U+2028/2029 which break JavaScript line handling, are escaped.
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }

    // ---- parser --------------------------------------------------------------------------------

    private static final class Parser {
        private final String text;
        private int position;

        Parser(String text) { this.text = text; }

        boolean atEnd() { return position >= text.length(); }

        JsonException error(String message) { return new JsonException(message + " (at character " + position + ")"); }

        void skipWhitespace() {
            while (position < text.length()) {
                char c = text.charAt(position);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') position++; else break;
            }
        }

        Object value(int depth) {
            if (depth > MAX_DEPTH) throw error("Nesting is deeper than " + MAX_DEPTH);
            if (atEnd()) throw error("Unexpected end of input");
            char c = text.charAt(position);
            return switch (c) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) yield number();
                    throw error("Unexpected character '" + printable(c) + "'");
                }
            };
        }

        private Object literal(String word, Object result) {
            if (!text.startsWith(word, position)) throw error("Invalid literal");
            position += word.length();
            return result;
        }

        private Map<String, Object> object(int depth) {
            position++; // {
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (peek() == '}') { position++; return map; }
            while (true) {
                skipWhitespace();
                if (peek() != '"') throw error("Object keys must be strings");
                String key = string();
                if (map.containsKey(key)) throw error("Duplicate object key \"" + key + "\"");
                skipWhitespace();
                if (peek() != ':') throw error("Expected ':' after object key");
                position++;
                skipWhitespace();
                map.put(key, value(depth + 1));
                skipWhitespace();
                char next = peek();
                position++;
                if (next == '}') return map;
                if (next != ',') { position--; throw error("Expected ',' or '}' in object"); }
            }
        }

        private List<Object> array(int depth) {
            position++; // [
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (peek() == ']') { position++; return list; }
            while (true) {
                skipWhitespace();
                list.add(value(depth + 1));
                skipWhitespace();
                char next = peek();
                position++;
                if (next == ']') return list;
                if (next != ',') { position--; throw error("Expected ',' or ']' in array"); }
            }
        }

        private String string() {
            position++; // opening quote
            StringBuilder out = new StringBuilder();
            while (true) {
                if (atEnd()) throw error("Unterminated string");
                char c = text.charAt(position++);
                if (c == '"') break;
                if (c < 0x20) { position--; throw error("Raw control character in string"); }
                if (c != '\\') { out.append(c); continue; }
                if (atEnd()) throw error("Unterminated escape");
                char escape = text.charAt(position++);
                switch (escape) {
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    case '/' -> out.append('/');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> out.append(unicodeEscape());
                    default -> { position--; throw error("Invalid escape '\\" + printable(escape) + "'"); }
                }
            }
            checkSurrogates(out);
            return out.toString();
        }

        private char unicodeEscape() {
            if (position + 4 > text.length()) throw error("Truncated \\u escape");
            int value = 0;
            for (int i = 0; i < 4; i++) {
                int digit = Character.digit(text.charAt(position + i), 16);
                if (digit < 0) throw error("Invalid \\u escape");
                value = value * 16 + digit;
            }
            position += 4;
            return (char) value;
        }

        private void checkSurrogates(CharSequence s) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (Character.isHighSurrogate(c)) {
                    if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) throw error("Unpaired surrogate in string");
                    i++;
                } else if (Character.isLowSurrogate(c)) {
                    throw error("Unpaired surrogate in string");
                }
            }
        }

        private Object number() {
            int start = position;
            if (peek() == '-') position++;
            if (atEnd()) throw error("Invalid number");
            if (text.charAt(position) == '0') {
                position++;
            } else if (text.charAt(position) >= '1' && text.charAt(position) <= '9') {
                while (!atEnd() && Character.isDigit(text.charAt(position)) && text.charAt(position) < 128) position++;
            } else {
                throw error("Invalid number");
            }
            boolean integer = true;
            if (!atEnd() && text.charAt(position) == '.') {
                integer = false;
                position++;
                int digits = position;
                while (!atEnd() && text.charAt(position) >= '0' && text.charAt(position) <= '9') position++;
                if (position == digits) throw error("Digits required after the decimal point");
            }
            if (!atEnd() && (text.charAt(position) == 'e' || text.charAt(position) == 'E')) {
                integer = false;
                position++;
                if (!atEnd() && (text.charAt(position) == '+' || text.charAt(position) == '-')) position++;
                int digits = position;
                while (!atEnd() && text.charAt(position) >= '0' && text.charAt(position) <= '9') position++;
                if (position == digits) throw error("Digits required in the exponent");
            }
            String token = text.substring(start, position);
            if (integer) {
                try {
                    return Long.parseLong(token);
                } catch (NumberFormatException tooBig) {
                    throw new JsonException("Integer " + token + " is out of range");
                }
            }
            double value = Double.parseDouble(token);
            if (Double.isInfinite(value)) throw new JsonException("Number " + token + " is out of range");
            return value;
        }

        private char peek() {
            if (atEnd()) throw error("Unexpected end of input");
            return text.charAt(position);
        }

        private static String printable(char c) {
            return c < 0x20 || c > 0x7e ? String.format("\\u%04x", (int) c) : String.valueOf(c);
        }
    }
}
