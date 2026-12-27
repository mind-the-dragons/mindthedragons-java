// JSON as the Hatchling reads and writes it.
//
// Java has no JSON in its standard library, and the Hatchling brings no package along. So it
// has a small reader and writer of its own. An object is a LinkedHashMap, so its names keep
// their order. A list is an ArrayList. A number is a Num, which keeps the text that was written,
// so a message that is written out again holds the same numbers.

package com.mindthedragons;

import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class Json {
    private Json() {
    }

    // A value nested deeper than this is not read.
    private static final int MAX_DEPTH = 200;

    /** A number, kept as the text that was written. */
    static final class Num {
        final String text;
        private final double value;

        Num(String text) {
            this.text = text;
            double read;
            try {
                read = Double.parseDouble(text);
            } catch (NumberFormatException problem) {
                read = Double.NaN;
            }
            this.value = read;
        }

        double value() {
            return value;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Num && ((Num) other).text.equals(text);
        }

        @Override
        public int hashCode() {
            return text.hashCode();
        }

        @Override
        public String toString() {
            return text;
        }
    }

    static final class NotJson extends RuntimeException {
        private static final long serialVersionUID = 1L;

        NotJson() {
            super("not JSON", null, false, false);
        }
    }

    // ---- Reading ----

    /** Reads one JSON text. It gives FAILED when the text is not exactly one JSON value. */
    static Object read(String text) {
        try {
            return new Reader(text).whole();
        } catch (NotJson | StackOverflowError problem) {
            return FAILED;
        }
    }

    /** What read gives back for a text that is not JSON. */
    static final Object FAILED = new Object();

    static Object read(byte[] text) {
        return read(new String(text, StandardCharsets.UTF_8));
    }

    private static final class Reader {
        private final String text;
        private int at;

        Reader(String text) {
            this.text = text;
        }

        Object whole() {
            space();
            Object value = value(0);
            space();
            // Anything after the first value means this is not one JSON text.
            if (at != text.length()) throw new NotJson();
            return value;
        }

        private void space() {
            while (at < text.length()) {
                char sign = text.charAt(at);
                if (sign != ' ' && sign != '\n' && sign != '\r' && sign != '\t') return;
                at++;
            }
        }

        private Object value(int depth) {
            if (at >= text.length() || depth > MAX_DEPTH) throw new NotJson();
            char sign = text.charAt(at);
            switch (sign) {
                case '{':
                    return object(depth);
                case '[':
                    return list(depth);
                case '"':
                    return string();
                case 't':
                    word("true");
                    return Boolean.TRUE;
                case 'f':
                    word("false");
                    return Boolean.FALSE;
                case 'n':
                    word("null");
                    return null;
                default:
                    return number();
            }
        }

        private void word(String word) {
            if (!text.startsWith(word, at)) throw new NotJson();
            at += word.length();
        }

        private Map<String, Object> object(int depth) {
            Map<String, Object> out = new LinkedHashMap<>();
            at++;
            space();
            if (at < text.length() && text.charAt(at) == '}') {
                at++;
                return out;
            }
            while (true) {
                space();
                if (at >= text.length() || text.charAt(at) != '"') throw new NotJson();
                String name = string();
                space();
                if (at >= text.length() || text.charAt(at) != ':') throw new NotJson();
                at++;
                space();
                out.put(name, value(depth + 1));
                space();
                if (at >= text.length()) throw new NotJson();
                char sign = text.charAt(at++);
                if (sign == '}') return out;
                if (sign != ',') throw new NotJson();
            }
        }

        private List<Object> list(int depth) {
            List<Object> out = new ArrayList<>();
            at++;
            space();
            if (at < text.length() && text.charAt(at) == ']') {
                at++;
                return out;
            }
            while (true) {
                space();
                out.add(value(depth + 1));
                space();
                if (at >= text.length()) throw new NotJson();
                char sign = text.charAt(at++);
                if (sign == ']') return out;
                if (sign != ',') throw new NotJson();
            }
        }

        private String string() {
            at++;
            int from = at;
            // Most texts have nothing to undo: they are taken as they stand.
            while (at < text.length()) {
                char sign = text.charAt(at);
                if (sign == '"') return text.substring(from, at++);
                if (sign == '\\') break;
                if (sign < 0x20) throw new NotJson();
                at++;
            }
            StringBuilder out = new StringBuilder(text.substring(from, at));
            while (at < text.length()) {
                char sign = text.charAt(at++);
                if (sign == '"') return out.toString();
                if (sign < 0x20) throw new NotJson();
                if (sign != '\\') {
                    out.append(sign);
                    continue;
                }
                if (at >= text.length()) throw new NotJson();
                char escaped = text.charAt(at++);
                switch (escaped) {
                    case '"':
                    case '\\':
                    case '/':
                        out.append(escaped);
                        break;
                    case 'b':
                        out.append('\b');
                        break;
                    case 'f':
                        out.append('\f');
                        break;
                    case 'n':
                        out.append('\n');
                        break;
                    case 'r':
                        out.append('\r');
                        break;
                    case 't':
                        out.append('\t');
                        break;
                    case 'u':
                        if (at + 4 > text.length()) throw new NotJson();
                        int code = 0;
                        for (int i = 0; i < 4; i++) {
                            int digit = Character.digit(text.charAt(at++), 16);
                            if (digit < 0) throw new NotJson();
                            code = code * 16 + digit;
                        }
                        out.append((char) code);
                        break;
                    default:
                        throw new NotJson();
                }
            }
            throw new NotJson();
        }

        private Num number() {
            int from = at;
            if (at < text.length() && text.charAt(at) == '-') at++;
            if (at >= text.length()) throw new NotJson();
            if (text.charAt(at) == '0') at++;
            else if (digits() == 0) throw new NotJson();
            if (at < text.length() && text.charAt(at) == '.') {
                at++;
                if (digits() == 0) throw new NotJson();
            }
            if (at < text.length() && (text.charAt(at) == 'e' || text.charAt(at) == 'E')) {
                at++;
                if (at < text.length() && (text.charAt(at) == '+' || text.charAt(at) == '-')) at++;
                if (digits() == 0) throw new NotJson();
            }
            return new Num(text.substring(from, at));
        }

        private int digits() {
            int from = at;
            while (at < text.length() && text.charAt(at) >= '0' && text.charAt(at) <= '9') at++;
            return at - from;
        }
    }

    // ---- Writing ----

    /** Writes a value as JSON: names in their order, numbers as they were written. */
    static String write(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value, false);
        return out.toString();
    }

    /**
     * Writes a value as JSON with the names of every object in alphabetical order and every number
     * the way JavaScript writes it, so the same definition always gives the same text, in every language.
     */
    static String stable(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value, true);
        return out.toString();
    }

    private static void write(StringBuilder out, Object value, boolean stable) {
        if (value == null) out.append("null");
        else if (value instanceof String) quote(out, (String) value);
        else if (value instanceof Boolean) out.append(((Boolean) value) ? "true" : "false");
        else if (value instanceof Num) out.append(stable ? numberText(((Num) value).value()) : ((Num) value).text);
        else if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) out.append(value.toString());
        else if (value instanceof Number) out.append(numberText(((Number) value).doubleValue()));
        else if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            List<String> names = new ArrayList<>(map.size());
            for (Object name : map.keySet()) names.add(String.valueOf(name));
            // In the order JavaScript sorts text, which is how Java compares text too: by UTF-16 code unit.
            if (stable) names.sort(null);
            out.append('{');
            boolean first = true;
            for (String name : names) {
                if (!first) out.append(',');
                first = false;
                quote(out, name);
                out.append(':');
                write(out, map.get(name), stable);
            }
            out.append('}');
        } else if (value instanceof Iterable) {
            out.append('[');
            boolean first = true;
            for (Object one : (Iterable<?>) value) {
                if (!first) out.append(',');
                first = false;
                write(out, one, stable);
            }
            out.append(']');
        } else if (value instanceof Object[]) {
            out.append('[');
            Object[] list = (Object[]) value;
            for (int at = 0; at < list.length; at++) {
                if (at > 0) out.append(',');
                write(out, list[at], stable);
            }
            out.append(']');
        } else quote(out, value.toString());
    }

    /** Writes text the way JSON.stringify does. Half of a character that takes two is written as an escape. */
    static void quote(StringBuilder out, String text) {
        out.append('"');
        for (int at = 0; at < text.length(); at++) {
            char sign = text.charAt(at);
            switch (sign) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\b':
                    out.append("\\b");
                    break;
                case '\f':
                    out.append("\\f");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                default:
                    boolean half = Character.isSurrogate(sign) && !(Character.isHighSurrogate(sign) && at + 1 < text.length() && Character.isLowSurrogate(text.charAt(at + 1)));
                    if (sign < 0x20 || half) {
                        out.append("\\u");
                        String hex = Integer.toHexString(sign);
                        for (int pad = hex.length(); pad < 4; pad++) out.append('0');
                        out.append(hex);
                    } else if (Character.isHighSurrogate(sign)) {
                        out.append(sign).append(text.charAt(++at));
                    } else out.append(sign);
            }
        }
        out.append('"');
    }

    /** Writes a number the way JavaScript does: 1.0 is "1", and the shortest text that reads back as the same number. */
    static String numberText(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) return "null";
        if (value == 0) return "0";
        if (value == Math.rint(value) && Math.abs(value) < 9.007199254740992e15) return Long.toString((long) value);
        // The fewest digits that read back as the same number.
        BigDecimal exact = new BigDecimal(value);
        BigDecimal shortest = exact;
        for (int digits = 1; digits <= 17; digits++) {
            BigDecimal rounded = exact.round(new MathContext(digits));
            if (rounded.doubleValue() == value) {
                shortest = rounded;
                break;
            }
        }
        shortest = shortest.stripTrailingZeros();
        String digits = shortest.unscaledValue().abs().toString();
        // The number is 0.digits times ten to the power of "point".
        int point = digits.length() - shortest.scale();
        StringBuilder out = new StringBuilder();
        if (value < 0) out.append('-');
        if (point > -6 && point <= 21) {
            if (point <= 0) {
                out.append("0.");
                for (int zero = point; zero < 0; zero++) out.append('0');
                out.append(digits);
            } else if (point >= digits.length()) {
                out.append(digits);
                for (int zero = digits.length(); zero < point; zero++) out.append('0');
            } else out.append(digits, 0, point).append('.').append(digits, point, digits.length());
            return out.toString();
        }
        out.append(digits.charAt(0));
        if (digits.length() > 1) out.append('.').append(digits, 1, digits.length());
        int exponent = point - 1;
        out.append('e').append(exponent < 0 ? '-' : '+').append(Math.abs(exponent));
        return out.toString();
    }

    // ---- Looking into a value ----

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object value) {
        return value instanceof List ? (List<Object>) value : null;
    }

    static Map<String, Object> object(Map<String, Object> in, String name) {
        return in == null ? null : object(in.get(name));
    }

    static List<Object> list(Map<String, Object> in, String name) {
        return in == null ? null : list(in.get(name));
    }

    static String text(Map<String, Object> in, String name) {
        Object value = in == null ? null : in.get(name);
        return value instanceof String ? (String) value : null;
    }

    static boolean isTrue(Map<String, Object> in, String name) {
        return in != null && Boolean.TRUE.equals(in.get(name));
    }

    /** A number of a value that was read, or one the customer's code gave. Null for anything else. */
    static Double number(Object value) {
        if (value instanceof Num) return ((Num) value).value();
        if (value instanceof Number) return ((Number) value).doubleValue();
        return null;
    }

    /** How long a text is in UTF-8, without writing it. */
    static int utf8Length(String text) {
        int length = 0;
        for (int at = 0; at < text.length(); at++) {
            char sign = text.charAt(at);
            if (sign < 0x80) length++;
            else if (sign < 0x800) length += 2;
            else if (Character.isHighSurrogate(sign) && at + 1 < text.length() && Character.isLowSurrogate(text.charAt(at + 1))) {
                length += 4;
                at++;
            } else length += 3;
        }
        return length;
    }
}
