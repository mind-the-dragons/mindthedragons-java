// Values the customer's code gives, turned into the Hatchling's own, and back.

package com.mindthedragons;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class Values {
    private Values() {
    }

    /** A copy of a value the customer's code gave, made of what the Hatchling's JSON is made of. */
    static Object own(Object value) {
        return own(value, 0);
    }

    private static Object own(Object value, int depth) {
        if (depth > 200) return null;
        if (value == null || value instanceof String || value instanceof Boolean || value instanceof Json.Num) return value;
        if (value instanceof Number) {
            if (value instanceof Double || value instanceof Float) return new Json.Num(Json.numberText(((Number) value).doubleValue()));
            return new Json.Num(value.toString());
        }
        if (value instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> one : ((Map<?, ?>) value).entrySet()) out.put(String.valueOf(one.getKey()), own(one.getValue(), depth + 1));
            return out;
        }
        if (value instanceof Iterable) {
            List<Object> out = new ArrayList<>();
            for (Object one : (Iterable<?>) value) out.add(own(one, depth + 1));
            return out;
        }
        if (value instanceof Object[]) {
            List<Object> out = new ArrayList<>();
            for (Object one : (Object[]) value) out.add(own(one, depth + 1));
            return out;
        }
        return value.toString();
    }

    /** A copy of one of the Hatchling's values for the customer's code: a number is a Long or a Double. */
    static Object plain(Object value) {
        if (value instanceof Json.Num) {
            Json.Num number = (Json.Num) value;
            if (number.text.indexOf('.') < 0 && number.text.indexOf('e') < 0 && number.text.indexOf('E') < 0) {
                try {
                    return Long.parseLong(number.text);
                } catch (NumberFormatException tooLong) {
                    return number.value();
                }
            }
            return number.value();
        }
        if (value instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> one : ((Map<?, ?>) value).entrySet()) out.put(String.valueOf(one.getKey()), plain(one.getValue()));
            return out;
        }
        if (value instanceof List) {
            List<Object> out = new ArrayList<>();
            for (Object one : (List<?>) value) out.add(plain(one));
            return out;
        }
        return value;
    }

    /** Reads a list of tools from JSON text: the list itself, the answer to "tools/list", or its result. */
    static List<Map<String, Object>> toolsFrom(String json) {
        if (json == null) return null;
        Object read = Json.read(json);
        Map<String, Object> whole = Json.object(read);
        if (whole != null && Json.object(whole, "result") != null) whole = Json.object(whole, "result");
        List<Object> listed = whole != null ? Json.list(whole, "tools") : Json.list(read);
        if (listed == null) return null;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object one : listed) {
            Map<String, Object> tool = Json.object(one);
            if (tool != null) out.add(tool);
        }
        return out;
    }

    static List<Map<String, Object>> toolsFrom(Collection<? extends Map<String, ?>> tools) {
        if (tools == null) return null;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, ?> one : tools) {
            Map<String, Object> tool = Json.object(own(one));
            if (tool != null) out.add(tool);
        }
        return out;
    }
}
