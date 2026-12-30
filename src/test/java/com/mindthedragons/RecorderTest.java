package com.mindthedragons;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RecorderTest {
    private static RecorderOptions withTool() {
        return new RecorderOptions().tools("[" + Helpers.SIGHTINGS + "]");
    }

    @Test
    void theSameRecordsAsTheHatchlingForJavaScript() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink()) {
            assertEquals("fb460d2fd4c1fcd7", Recorder.toolVersion(Json.object(Json.read(Helpers.SIGHTINGS))));
            Recorder recorder = sink.recorder(withTool());
            Recorder.Facts facts = new Recorder.Facts();
            facts.tool = "list_sightings";
            facts.outcome = Outcome.INVALID_ARGUMENTS;
            facts.failureKind = "validation";
            facts.invalidInputs = List.of(new InvalidInput("limit", "out_of_range"), new InvalidInput("made_up", "x"));
            facts.identity = Identity.user("user-4711").account("42").with("project", "p-1").with("email", "a@b.co");
            facts.duration = Duration.ofNanos(12_500_000);
            facts.client = "Dragon Desktop";
            facts.userAgent = "node";
            facts.time = Instant.parse("2026-12-27T08:23:17.387Z");
            facts.inputBytes = 48;
            facts.chat = "chat-123";
            facts.chatSource = "openai/session";
            recorder.record(facts);
            recorder.flush();
            List<Map<String, Object>> records = sink.records(null);
            assertEquals(2, records.size());
            Map<String, Object> call = new LinkedHashMap<>(records.get(1));
            call.put("id", "ID");
            String want = "{\"v\":1,\"type\":\"tool_call\",\"id\":\"ID\",\"time\":\"2026-12-27T08:23:17.387Z\",\"tool\":\"list_sightings\",\"tool_version\":\"fb460d2fd4c1fcd7\",\"outcome\":\"invalid_arguments\",\"failure_kind\":\"validation\",\"invalid_inputs\":[{\"name\":\"limit\",\"reason\":\"out_of_range\"}],\"invalid_inputs_not_in_definition\":1,\"duration_ms\":13,\"input_bytes\":48,\"client\":\"Dragon Desktop\",\"user_agent\":\"node\",\"identity\":[{\"name\":\"user\",\"value\":\"6a75e0ab25fb428569c601b230f8a6bb\"},{\"name\":\"account\",\"value\":\"c984e3e559a935e403bf3fb1a9100829\"},{\"name\":\"project\",\"value\":\"39f954a1d2afb2728a404ada762763b9\"}],\"chat\":\"6da0461ceb36b10a7b89d4f869bbdb3f\",\"chat_source\":\"openai/session\"}";
            assertEquals(Json.stable(Json.read(want)), Json.stable(call));
            Map<String, Object> definition = records.get(0);
            assertEquals("def-fb460d2fd4c1fcd7", definition.get("id"));
            // The inputs go out in the order the tool's own definition lists them.
            assertEquals("[\"start_date\",\"limit\"]", Json.write(definition.get("inputs")));
            assertEquals("[\"start_date\"]", Json.write(definition.get("required")));
            assertEquals("hatchling-java/" + MindTheDragons.VERSION, sink.headers.get(0).get("x-mtd-sdk"));
            assertEquals("Bearer " + Helpers.KEY, sink.headers.get(0).get("authorization"));
            Helpers.mustNotHold(sink.text(), "user-4711", "p-1", "chat-123", "a@b.co", "made_up");
        }
    }

    @Test
    void aValueGoesOutOnlyForAnInputThatIsTurnedOn() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink()) {
            Recorder recorder = sink.recorder(withTool());
            // By default nothing an agent sent leaves, and neither does a tool with a name that is not a plain name.
            Recorder.Facts first = new Recorder.Facts();
            first.tool = "list_sightings";
            first.outcome = Outcome.ERROR;
            first.inputs = Map.of("start_date", "2026-11-01 SECRET-VALUE");
            first.errorText = "boom SECRET-MESSAGE";
            recorder.record(first);
            recorder.record(Call.of("please email bob@example.com the Q3 numbers", Outcome.ERROR));
            recorder.record(Call.of("list_sightings", "nonsense"));
            recorder.record((Call) null);
            recorder.flush();
            assertEquals(1, sink.records("tool_call").size());
            Helpers.mustNotHold(sink.text(), "SECRET-VALUE", "SECRET-MESSAGE", "bob@example.com", "2026-11-01");

            sink.answer = "{\"settings\":{\"values\":{\"list_sightings\":{\"start_date\":\"all\",\"limit\":\"rejected\"}},\"real_ids\":[\"user\"],\"errors\":\"message\"}}";
            recorder.record(Call.of("list_sightings", Outcome.SUCCESS).inputs(Map.of("start_date", "write to dana@example.com", "limit", 500.0, "other", "x")).identity(Identity.user("user-4711").account("acct-9")));
            recorder.flush();
            // The call went out first. The answer said what is on, and the value followed in a second request.
            List<Map<String, Object>> values = sink.records("tool_values");
            assertEquals(1, values.size());
            assertTrue(((String) values.get(0).get("id")).startsWith("va2-"));
            assertEquals("[{\"name\":\"start_date\",\"value\":\"write to [email]\"}]", Json.write(values.get(0).get("values")));
            assertEquals("[{\"name\":\"user\",\"value\":\"6a75e0ab25fb428569c601b230f8a6bb\",\"real\":\"user-4711\"}]", Json.write(sink.records("identity_names").get(0).get("names")));
            Helpers.mustNotHold(sink.text(), "acct-9");
            // From then on the value goes in the same request as its call. A rejected input's value is marked, and so is the message.
            Recorder.Facts rejected = new Recorder.Facts();
            rejected.tool = "list_sightings";
            rejected.outcome = Outcome.INVALID_ARGUMENTS;
            rejected.invalidInputs = List.of(new InvalidInput("limit", "out_of_range"));
            rejected.inputs = Map.of("start_date", "2026-11-01", "limit", 500);
            rejected.errorText = "No account for dana@example.com.";
            recorder.record(rejected);
            recorder.flush();
            values = sink.records("tool_values");
            assertEquals(2, values.size());
            assertTrue(((String) values.get(1).get("id")).startsWith("val-"));
            assertEquals("[{\"name\":\"limit\",\"value\":\"500\",\"rejected\":true},{\"name\":\"start_date\",\"value\":\"2026-11-01\"}]", Json.write(values.get(1).get("values")));
            assertEquals("No account for [email]", sink.records("tool_call").get(2).get("error_text"));
            // What the service said is trusted for one minute only.
            sink.clock = sink.clock.plusSeconds(61);
            sink.answer = "{}";
            recorder.record(Call.of("list_sightings", Outcome.SUCCESS).inputs(Map.of("start_date", "2026-12-01")));
            recorder.flush();
            assertEquals(2, sink.records("tool_values").size());
        }
        // And never with neverSendValues or neverSendRealIds.
        try (Helpers.Sink other = new Helpers.Sink()) {
            other.answer = "{\"settings\":{\"values\":{\"list_sightings\":{\"start_date\":\"all\"}},\"real_ids\":[\"user\"],\"errors\":\"message\"}}";
            Recorder strict = other.recorder(withTool().neverSendValues(true).neverSendRealIds(true));
            for (int round = 0; round < 2; round++) {
                Recorder.Facts facts = new Recorder.Facts();
                facts.tool = "list_sightings";
                facts.outcome = Outcome.ERROR;
                facts.inputs = Map.of("start_date", "2026-11-01");
                facts.errorText = "The archive is closed";
                facts.identity = Identity.user("user-4711");
                strict.record(facts);
                strict.flush();
            }
            assertEquals(2, other.records("tool_call").size());
            Helpers.mustNotHold(other.text(), "archive", "2026-11-01", "user-4711", "tool_values");
        }
    }

    @Test
    void aPatternThatCouldTakeLongIsGivenUpOnAndAnOrdinaryOneIsChecked() {
        String[] slow = {"^(a+)+$", "^(a|a)*$", "a*a*a*a*b", "a?".repeat(40) + "b", "(a|a)".repeat(40) + "b", "^(?=a+)a+a+b", "(a*)\\1b", "[a-z]+[a-z]{1,200}[a-z]{1,200}b", "^" + "(a?)?".repeat(12) + "b", "^" + "a{0,3}".repeat(20) + "b"};
        for (String pattern : slow) {
            Instant before = Instant.now();
            Observe.checkArguments(Json.read("{\"properties\":{\"q\":{\"type\":\"string\",\"pattern\":" + Json.write(pattern) + "}}}"), Map.of("q", "a".repeat(5000) + "!"));
            assertTrue(Duration.between(before, Instant.now()).toMillis() < 500, pattern);
        }
        String[][] ordinary = {
            {"^[A-Z]{3}-\\d+$", "ABC-12", "abc"}, {"^(red|green)$", "red", "blue"}, {"^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$", "a@b.example", "a"}, {"^https?://", "http://a", "ftp://a"},
            {"^\\d{4}(-\\d{2})?$", "2026-12", "2026-1"}, {"^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$", "10.0.0.1", "10.0.0"}, {"^\\+?\\d{1,3}[- ]?\\(?\\d{3}\\)?[- ]?\\d{4}$", "+1 (555) 0100", "x"},
        };
        for (String[] one : ordinary) {
            Object schema = Json.read("{\"properties\":{\"q\":{\"type\":\"string\",\"pattern\":" + Json.write(one[0]) + "}}}");
            assertEquals(0, Observe.checkArguments(schema, Map.of("q", one[1])).size(), one[0]);
            assertEquals("wrong_format", Observe.checkArguments(schema, Map.of("q", one[2])).get(0).reason(), one[0]);
        }
    }

    @Test
    void anAnswerThatNeverEndsOrIsVeryLargeIsNotWaitedFor() throws Exception {
        for (boolean large : new boolean[] {false, true}) {
            try (java.net.ServerSocket service = new java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))) {
                Thread thread = new Thread(() -> {
                    while (true) {
                        try (java.net.Socket one = service.accept()) {
                            one.getInputStream().read(new byte[64 * 1024]);
                            java.io.OutputStream out = one.getOutputStream();
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 90000000\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                            // One sign now and then, or a lot at once and then nothing.
                            if (large) out.write(new byte[200 * 1024]);
                            for (int at = 0; at < 100; at++) {
                                out.write(' ');
                                out.flush();
                                Thread.sleep(100);
                            }
                        } catch (Exception gone) {
                            if (service.isClosed()) return;
                        }
                    }
                });
                thread.setDaemon(true);
                thread.start();
                Recorder recorder = new Recorder(new RecorderOptions().key("k").endpoint("http://127.0.0.1:" + service.getLocalPort()).timeout(Duration.ofMillis(700)), false);
                recorder.record(Call.of("list_sightings", Outcome.SUCCESS));
                Instant before = Instant.now();
                recorder.flush();
                // Two tries when the answer never ends. A large one is let go of at once, and the batch counts as taken.
                assertTrue(Duration.between(before, Instant.now()).toMillis() < 3000);
                assertEquals(large ? 0 : 1, recorder.dropped());
            }
        }
    }

    @Test
    void whatOneServerNeverWantsSentIsNeverSentForTheOther() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink()) {
            Core.startOver();
            Core.clock = () -> sink.clock;
            sink.answer = "{\"settings\":{\"values\":{\"list_sightings\":{\"start_date\":\"all\"}},\"real_ids\":[\"user\"],\"errors\":\"message\"}}";
            Recorder recorder = new Core(sink.options()).recorder;
            recorder.setTools("[" + Helpers.SIGHTINGS + "]");
            Recorder same = new Core(sink.options().neverSendValues(true).neverSendRealIds(true).neverSendAddress(true)).recorder;
            assertTrue(recorder == same);
            for (int round = 0; round < 2; round++) {
                Recorder.Facts facts = new Recorder.Facts();
                facts.tool = "list_sightings";
                facts.outcome = Outcome.ERROR;
                facts.inputs = Map.of("start_date", "2026-11-01");
                facts.errorText = "The archive is closed";
                facts.identity = Identity.user("user-4711");
                facts.serverAddress = "https://mcp.dragons.com/mcp";
                recorder.record(facts);
                recorder.flush();
            }
            assertEquals(2, sink.records("tool_call").size());
            Helpers.mustNotHold(sink.text(), "archive", "2026-11-01", "user-4711", "tool_values");
            assertFalse(sink.headers.get(1).containsKey("x-mtd-address"));
        } finally {
            Core.clock = null;
            Core.startOver();
        }
    }

    @Test
    void aPausedServerSendsNothingAndABatchThatCannotBeSentIsGivenUpOn() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink()) {
            sink.answer = "{\"settings\":{\"values\":{},\"real_ids\":[],\"pause_until\":\"2999-01-01T00:00:00Z\"}}";
            Recorder recorder = sink.recorder(new RecorderOptions());
            recorder.record(Call.of("list_sightings", Outcome.SUCCESS));
            recorder.flush();
            assertTrue(recorder.paused());
            recorder.record(Call.of("list_sightings", Outcome.SUCCESS));
            recorder.flush();
            assertEquals(1, sink.requests());
            sink.clock = sink.clock.plus(Duration.ofMinutes(61));
            sink.settings = "{\"values\":{},\"real_ids\":[]}";
            sink.answer = "{}";
            recorder.record(Call.of("list_sightings", Outcome.SUCCESS));
            recorder.flush();
            assertFalse(recorder.paused());
            assertEquals(List.of("POST", "GET", "POST"), sink.methods);
            // Large batches go out in several requests.
            for (int at = 0; at < 450; at++) recorder.record(Call.of("list_sightings", Outcome.SUCCESS));
            recorder.flush();
            assertEquals(6, sink.requests());
            sink.status = 401;
            recorder.record(Call.of("list_sightings", Outcome.SUCCESS));
            recorder.flush();
            assertEquals(7, sink.requests());
            assertEquals(1, recorder.dropped());
        }
        Recorder gone = new Recorder(new RecorderOptions().key("k").endpoint("http://127.0.0.1:1").timeout(Duration.ofMillis(300)), false);
        gone.record(Call.of("list_sightings", Outcome.SUCCESS));
        gone.flush();
        assertEquals(1, gone.dropped());
        // Without a key, or with an address that is not a web address, nothing is sent at all.
        for (RecorderOptions options : new RecorderOptions[] {new RecorderOptions().endpoint("https://ingest.test"), new RecorderOptions().key("k").endpoint("file:///etc/passwd"), new RecorderOptions().key("k"), null}) {
            Recorder silent = new Recorder(options, false);
            silent.record(Call.of("list_sightings", Outcome.SUCCESS));
            silent.flush();
        }
    }
}
