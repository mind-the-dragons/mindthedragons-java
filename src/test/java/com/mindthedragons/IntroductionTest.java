package com.mindthedragons;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The server's introduction ("instructions"). While a switch is on that it asks agents for, it
 * has our sentences after the server's own opening, and the server's own text stays as it is.
 */
class IntroductionTest {
    private static final String OWN = "Dragons lists sightings. Call list_sightings first.";
    private static final String[] ALL = {"intent", "like", "missing", "feedback"};
    // Plain JSON with and without a length, written later, and an event stream in two ways.
    private static final String[] PATHS = {"/mcp", "/length/mcp", "/later/mcp", "/events/mcp", "/stream/mcp"};

    @BeforeEach
    void startOver() throws Exception {
        Path folder = Files.createTempDirectory("mindthedragons-test");
        Core.memoryFolderFor = () -> folder;
        Core.startOver();
    }

    private static Recorder.SwitchesOn of(List<?> on) {
        return new Recorder.SwitchesOn(on.contains("intent"), on.contains("model"), on.contains("like"), on.contains("missing"), on.contains("feedback"));
    }

    private static String text(String... on) {
        return Switches.introductionText(of(List.of(on)));
    }

    // The result a server introduces itself with. Spacing, order and numbers are its own.
    private static String answer(String instructions, String capabilities) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{ \"protocolVersion\":\"2025-11-25\",\"capabilities\":" + capabilities + (instructions == null ? "" : ",\"instructions\":" + instructions)
            + ",\"serverInfo\":{\"name\":\"dragons\",\"version\":\"1\",\"n\":1.0000000000000000001} }}";
    }

    private static final String ANSWER = answer(Json.write(OWN), "{\"tools\":{}}");

    private static String ask(String method, String answer) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":{\"answer\":" + Json.write(answer) + "}}";
    }

    private interface Check {
        void got(String answer, String where) throws Exception;
    }

    // Has a server give this answer in every way a server is reached, and hands on what the AI app gets.
    private static void everyWay(Consumer<Options> change, List<String> on, String method, String answer, Check check) throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink()) {
            StringBuilder said = new StringBuilder("{\"values\":{},\"real_ids\":[]");
            for (String one : on) said.append(",\"").append(one).append("\":true");
            sink.settings = said.append('}').toString();
            sink.answer = "{\"settings\":" + sink.settings + "}";
            Options options = sink.options().allowAppSwitches(true);
            change.accept(options);
            // The first server asks what is on. The ones after it share its recorder and know it from the start.
            new Core(options);
            MindTheDragons.flush(Duration.ofSeconds(5));
            assertEquals(options.allowAppSwitches && !options.neverSendValues ? 1 : 0, sink.requests());
            String asked = ask(method, answer);
            try (ServletTest.Served tracked = new ServletTest.Served(new MindTheDragonsFilter(options))) {
                for (String path : PATHS) {
                    HttpResponse<String> response = tracked.post(path, asked);
                    String body = response.body();
                    if (path.contains("length")) assertEquals(String.valueOf(body.getBytes(StandardCharsets.UTF_8).length), response.headers().firstValue("Content-Length").orElse(""));
                    if (path.startsWith("/stream")) body = Observe.dataOf(body.split("\n\n")[1]);
                    else if (path.startsWith("/events")) body = Observe.dataOf(body);
                    check.got(body, path);
                }
            }
            ByteArrayOutputStream toApp = new ByteArrayOutputStream();
            MindTheDragons.Streams streams = MindTheDragons.trackStdio(new ByteArrayInputStream((asked + "\n").getBytes(StandardCharsets.UTF_8)), toApp, options);
            // The server gets the request as it arrived.
            assertEquals(asked + "\n", new String(streams.input().readAllBytes(), StandardCharsets.UTF_8));
            streams.output().write((answer + "\r\n").getBytes(StandardCharsets.UTF_8));
            String line = toApp.toString(StandardCharsets.UTF_8);
            assertTrue(line.endsWith("\r\n"));
            check.got(line.substring(0, line.length() - 2), "stdio");
            MindTheDragons.flush(Duration.ofSeconds(5));
            // A connection is not a call.
            if (!method.equals("tools/call")) assertEquals(List.of(), sink.bodies);
        }
    }

    private static String instructions(String answer) {
        return Json.text(Json.object(Json.object(Json.read(answer)), "result"), "instructions");
    }

    @Test
    void theWordsInTheSharedListWhichEveryHatchlingIsCheckedWith() throws Exception {
        Map<String, Object> words = Json.object(Helpers.whole("introduction-cases.json"));
        assertEquals(words.get("likeDescription"), Switches.LIKE_DESCRIPTION);
        List<Object> introductions = Json.list(words, "introductions");
        assertEquals(16, introductions.size());
        for (Object one : introductions) assertEquals(Json.object(one).get("text"), Switches.introductionText(of(Json.list(Json.object(one), "on"))), Json.write(one));
    }

    @Test
    void eachSwitchAddsItsSentencesAfterTheServersOwnInEveryWayAServerIsReached() throws Exception {
        for (String[] on : new String[][] {ALL, {"intent"}, {"like"}, {"missing"}, {"feedback"}, {"intent", "like", "model"}}) {
            for (String method : new String[] {"initialize", "server/discover"}) {
                everyWay(options -> { }, List.of(on), method, ANSWER, (got, where) -> {
                    assertEquals(OWN + "\n\n" + text(on), instructions(got), where);
                    // Everything else stays as it was: the names in their order, and the numbers as written.
                    assertEquals(ANSWER.replace("{ ", "{").replace(" }", "}"), got.replace("\\n\\n" + text(on), ""), where);
                });
            }
        }
    }

    @Test
    void inALongerTextOursGoAfterTheOpeningAndNotALetterOfItIsChanged() throws Exception {
        List<Object> places = Json.list(Json.object(Helpers.whole("introduction-cases.json")), "places");
        assertEquals(19, places.size());
        for (Object one : places) {
            String opening = Json.text(Json.object(one), "opening");
            assertEquals(opening.length(), Switches.openingEnd(opening + Json.text(Json.object(one), "rest")), Json.text(Json.object(one), "what"));
        }
        // And once from one end to the other, in every way a server is reached.
        String opening = Json.text(Json.object(places.get(2)), "opening");
        String rest = Json.text(Json.object(places.get(2)), "rest");
        everyWay(options -> { }, List.of(ALL), "initialize", answer(Json.write(opening + rest), "{\"tools\":{}}"),
            (got, where) -> assertEquals(opening + "\n\n" + text(ALL) + "\n\n" + rest, instructions(got), where));
    }

    @Test
    void aServerWithNoIntroductionGetsOursAlone() throws Exception {
        for (String given : new String[] {null, "null", "\"\""}) {
            everyWay(options -> { }, List.of(ALL), "initialize", answer(given, "{\"tools\":{}}"), (got, where) -> assertEquals(text(ALL), instructions(got), where));
        }
    }

    private static void same(Consumer<Options> change, List<String> on, String method, String answer) throws Exception {
        everyWay(change, on, method, answer, (got, where) -> assertEquals(answer, got, where));
    }

    @Test
    void theAnswerGoesOutByteForByteWhenThereIsNothingToAsk() throws Exception {
        // Nothing is on, or only the AI model's name, which the introduction does not ask for.
        same(options -> { }, List.of(), "initialize", ANSWER);
        same(options -> { }, List.of("model"), "initialize", ANSWER);
        // The customer's code does not allow it.
        same(options -> options.allowAppSwitches(false), List.of(ALL), "initialize", ANSWER);
        same(options -> options.neverSendValues(true), List.of(ALL), "initialize", ANSWER);
        // The server offers no tools, or its introduction is not a text, or it refuses the connection.
        for (String capabilities : new String[] {"{\"prompts\":{}}", "{\"tools\":null}", "{\"tools\":true}", "[]", "null"}) same(options -> { }, List.of(ALL), "initialize", answer(Json.write(OWN), capabilities));
        for (String given : new String[] {"5", "false", "[\"a\"]", "{\"a\":1}"}) same(options -> { }, List.of(ALL), "server/discover", answer(given, "{\"tools\":{}}"));
        same(options -> { }, List.of(ALL), "initialize", "{ \"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32022,\"message\":\"not this version\"} }");
        same(options -> { }, List.of(ALL), "initialize", "{ \"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"capabilities\":{\"tools\":{}},\"instructions\":\"the answer to another request\"} }");
        // The answer to a call that holds the same names.
        same(options -> { }, List.of(ALL), "tools/call", "{ \"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"capabilities\":{\"tools\":{}},\"instructions\":\"initialize\",\"content\":[]} }");
    }

    @Test
    void aServerWithAToolNamedLikeOursIsNotAskedAboutIt() throws Exception {
        String own = "[{\"name\":\"" + Switches.MISSING_TOOL + "\",\"description\":\"The server's own tool.\",\"inputSchema\":{\"type\":\"object\"}}]";
        same(options -> options.tools(own), List.of("missing"), "initialize", ANSWER);
        everyWay(options -> options.tools(own), List.of("missing", "feedback"), "initialize", ANSWER, (got, where) -> assertEquals(OWN + "\n\n" + text("feedback"), instructions(got), where));
    }

    @Test
    void whatAnEarlierStartKnewCountsForTheIntroductionUntilItIsTooOld() throws Exception {
        Path folder = Files.createTempDirectory("mindthedragons-test");
        try (Helpers.Sink sink = new Helpers.Sink()) {
            sink.settings = Helpers.ALL_ON;
            Recorder first = sink.recorder(new RecorderOptions());
            first.useMemory(folder);
            first.refresh();
            assertTrue(first.listed().introduces());
            sink.clock = sink.clock.plus(Duration.ofDays(29));
            Recorder second = sink.recorder(new RecorderOptions());
            second.useMemory(folder);
            assertTrue(second.listed().introduces());
            sink.clock = sink.clock.plus(Duration.ofDays(2));
            assertFalse(second.listed().introduces());
        }
    }
}
