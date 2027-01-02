package com.mindthedragons;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FiltersTest {
    @Test
    void theModelAnAppNamesOnTheCallGoesFirst() {
        assertEquals("gpt-6.3-astra", Observe.modelSaid(Map.of("_meta", Map.of("x-codex-turn-metadata", Map.of("model", "gpt-6.3-astra"))), "written"));
        for (Object model : List.of(" ", 5, "x".repeat(2000))) {
            assertEquals("written", Observe.modelSaid(Map.of("_meta", Map.of("x-codex-turn-metadata", Map.of("model", model))), "written"));
        }
        assertEquals("written", Observe.modelSaid(Map.of("_meta", "text"), "written"));
        assertEquals("written", Observe.modelSaid(Map.of(), "written"));
    }

    @Test
    void aSignThatCountsAsTheSameLetterDoesNotHideASecret() {
        // The long s and the sign for kelvin.
        assertEquals("", Filters.safeValue("note", "pa\u017f\u017fword: hunter2"));
        assertEquals("", Filters.safeValue("note", "to\u212aen=abc123"));
    }

    @Test
    void valuesReasonsAndModelNamesAgainstTheSharedCases() throws Exception {
        List<String> wrong = new ArrayList<>();
        int count = 0;
        for (Object one : Helpers.cases("safe-value-cases.json")) {
            count++;
            String got = Filters.safeValue(Json.text(Json.object(one), "name"), Helpers.joined(one));
            if (!got.equals(Helpers.want(one))) wrong.add("value " + Helpers.joined(one) + ": got \"" + got + "\", want \"" + Helpers.want(one) + "\"");
        }
        assertTrue(count >= 100);
        count = 0;
        for (Object one : Helpers.cases("safe-reason-cases.json")) {
            count++;
            String got = Filters.safeReason(Helpers.joined(one));
            if (!got.equals(Helpers.want(one))) wrong.add("reason " + Helpers.joined(one) + ": got \"" + got + "\", want \"" + Helpers.want(one) + "\"");
        }
        assertTrue(count >= 30);
        count = 0;
        for (Object one : Helpers.cases("model-name-cases.json")) {
            count++;
            String got = Filters.safeModel(Helpers.joined(one));
            if (!got.equals(Helpers.want(one))) wrong.add("model " + Helpers.joined(one) + ": got \"" + got + "\", want \"" + Helpers.want(one) + "\"");
        }
        assertTrue(count >= 30);
        assertEquals(List.of(), wrong);
    }

    @Test
    void plainIdsAndAddressesAgainstTheSharedCases() throws Exception {
        List<String> wrong = new ArrayList<>();
        int count = 0;
        for (Object one : Helpers.cases("plain-id-cases.json")) {
            count++;
            boolean got = Filters.plainId(Helpers.joined(one));
            if (got != Boolean.TRUE.equals(Json.object(one).get("want"))) wrong.add("id " + Helpers.joined(one) + ": got " + got);
        }
        assertTrue(count >= 20);
        count = 0;
        for (Object one : Helpers.cases("address-cases.json")) {
            count++;
            Map<String, Object> each = Json.object(one);
            String got = Filters.publicAddress(Json.text(each, "seen"));
            if (!got.equals(Json.text(each, "sent"))) wrong.add("address " + each.get("seen") + ": got \"" + got + "\", want \"" + each.get("sent") + "\"");
        }
        assertTrue(count >= 30);
        assertEquals(List.of(), wrong);
    }

    @Test
    void numbersAreWrittenTheWayJavaScriptWritesThem() {
        double[] numbers = {1.0, -0.0, 50.5, 0.1, 1e21, 1e-7, 123456789012345680000.0, 0.000001, 1.5e300, -2.5e-9, 9007199254740993.0, 4.35, 5e-324};
        String[] want = {"1", "0", "50.5", "0.1", "1e+21", "1e-7", "123456789012345680000", "0.000001", "1.5e+300", "-2.5e-9", "9007199254740992", "4.35", "5e-324"};
        for (int at = 0; at < numbers.length; at++) assertEquals(want[at], Json.numberText(numbers[at]));
        // A message that is written out again holds the same numbers and the same names in the same order.
        String text = "{\"b\":1.0000000000000000001,\"a\":[1e2,-0,\"\\u00e9\\ud83d\\ude00\\n\"],\"c\":{}}";
        assertEquals("{\"b\":1.0000000000000000001,\"a\":[1e2,-0,\"\u00e9\ud83d\ude00\\n\"],\"c\":{}}", Json.write(Json.read(text)));
        for (String bad : new String[] {"", "{", "[1,]", "{\"a\":1}x", "01", "\"\t\"", "nul", "{'a':1}"}) assertTrue(Json.read(bad) == Json.FAILED, bad);
    }
}
