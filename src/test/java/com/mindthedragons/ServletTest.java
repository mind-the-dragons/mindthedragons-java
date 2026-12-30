package com.mindthedragons;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ServletTest {
    @BeforeEach
    void startOver() throws Exception {
        Path folder = Files.createTempDirectory("mindthedragons-test");
        Core.memoryFolderFor = () -> folder;
        Core.startOver();
    }

    /** A hand-written MCP server behind a servlet. The path says how it answers. */
    static final class Dragons extends HttpServlet {
        private static final long serialVersionUID = 1L;

        @Override
        protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
            String how = request.getRequestURI();
            String body = how.contains("reader") ? request.getReader().lines().reduce("", (a, b) -> a + b) : new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String answer = Helpers.answerFor(body);
            if (request.getHeader("X-User") != null) MindTheDragons.identify(new Identity().with("project", "p-" + request.getHeader("X-User")));
            if (answer == null) {
                response.setStatus(202);
                return;
            }
            if (request.getHeader("X-Refuse") != null) {
                response.setStatus(401);
                return;
            }
            if (how.startsWith("/stream")) {
                // An event stream, written after the servlet's own code returned, the way the official package does.
                response.setContentType("text/event-stream");
                response.setCharacterEncoding("UTF-8");
                response.setHeader("Mcp-Session-Id", "session-1");
                PrintWriter writer = response.getWriter();
                AsyncContext async = request.startAsync();
                async.setTimeout(0);
                new Thread(() -> {
                    writer.write("event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progress\":1}}\n\n");
                    writer.flush();
                    writer.write("id: 7\nevent: message\ndata: " + answer.substring(0, 20));
                    writer.flush();
                    writer.write(answer.substring(20) + "\n\n");
                    writer.flush();
                    async.complete();
                }).start();
                return;
            }
            byte[] text = answer.getBytes(StandardCharsets.UTF_8);
            response.setContentType("application/json");
            if (how.startsWith("/later")) {
                // Plain JSON, written after the servlet's own code returned.
                AsyncContext async = request.startAsync();
                new Thread(() -> {
                    try {
                        async.getResponse().getOutputStream().write(text);
                        async.complete();
                    } catch (IOException problem) {
                        throw new IllegalStateException(problem);
                    }
                }).start();
                return;
            }
            if (how.contains("length")) response.setContentLength(text.length);
            if (how.contains("packed")) {
                response.setHeader("Content-Encoding", "gzip");
                java.io.ByteArrayOutputStream packed = new java.io.ByteArrayOutputStream();
                try (java.util.zip.GZIPOutputStream pack = new java.util.zip.GZIPOutputStream(packed)) {
                    pack.write(text);
                }
                response.getOutputStream().write(packed.toByteArray());
                return;
            }
            if (how.contains("events")) {
                // A short stream, written with a length.
                byte[] event = ("data: " + answer + "\n\n").getBytes(StandardCharsets.UTF_8);
                response.setContentType("text/event-stream");
                response.setContentLength(event.length);
                response.getOutputStream().write(event);
                return;
            }
            if (how.contains("letters")) {
                // Text written sign by sign, with a character that takes two, and one half at the end.
                response.setContentType("application/json;charset=UTF-8");
                PrintWriter writer = response.getWriter();
                for (char sign : ("{\"heard\":" + Json.write(body) + ",\"dragon\":\"\ud83d\udc09\"}").toCharArray()) writer.write(sign);
                writer.flush();
                writer.write('\ud83d');
                return;
            }
            response.getOutputStream().write(text, 0, 15);
            response.getOutputStream().write(text, 15, text.length - 15);
        }
    }

    static final class Served implements AutoCloseable {
        private final Tomcat tomcat = new Tomcat();
        final String address;
        private final HttpClient client = HttpClient.newHttpClient();

        Served(MindTheDragonsFilter filter) throws Exception {
            this(filter, Map.of());
        }

        Served(MindTheDragonsFilter filter, Map<String, String> settings) throws Exception {
            Path base = Files.createTempDirectory("mindthedragons-tomcat");
            tomcat.setBaseDir(base.toString());
            tomcat.setPort(0);
            tomcat.getConnector();
            Context context = tomcat.addContext("", base.toString());
            Wrapper wrapper = Tomcat.addServlet(context, "dragons", new Dragons());
            wrapper.setAsyncSupported(true);
            context.addServletMappingDecoded("/*", "dragons");
            if (filter != null) {
                FilterDef definition = new FilterDef();
                definition.setFilterName("mindthedragons");
                definition.setFilter(filter);
                definition.setAsyncSupported("true");
                settings.forEach(definition::addInitParameter);
                context.addFilterDef(definition);
                FilterMap map = new FilterMap();
                map.setFilterName("mindthedragons");
                map.addURLPattern("/*");
                for (DispatcherType type : EnumSet.of(DispatcherType.REQUEST)) map.setDispatcher(type.name());
                context.addFilterMap(map);
            }
            tomcat.start();
            address = "http://127.0.0.1:" + tomcat.getConnector().getLocalPort();
        }

        HttpResponse<String> post(String path, String body, String... headers) throws Exception {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(address + path)).header("Content-Type", "application/json").header("User-Agent", "dragon-desktop/1.0")
                .POST(HttpRequest.BodyPublishers.ofString(body));
            for (int at = 0; at < headers.length; at += 2) request.header(headers[at], headers[at + 1]);
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        @Override
        public void close() throws org.apache.catalina.LifecycleException {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    private static String shown(HttpResponse<String> response) {
        return response.statusCode() + " " + response.headers().firstValue("Content-Type").orElse("") + " " + response.headers().firstValue("Content-Length").orElse("") + " " + response.body();
    }

    @Test
    void theServerAnswersTheSameWithAndWithoutTheHatchling() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink(); Served plain = new Served(null);
            Served tracked = new Served(new MindTheDragonsFilter(sink.options()).identify(request -> Identity.user(request.getHeader("X-User"))))) {
            String odd = Helpers.call(1, "{ \"start_date\" : \"2026-11-01\" , \"limit\":1e1}");
            String[][] asked = {
                {"/mcp", Helpers.HELLO}, {"/mcp", Helpers.LIST_TOOLS}, {"/mcp", odd, "X-User", "user-4711"}, {"/length/mcp", odd}, {"/reader/mcp", odd},
                {"/mcp", Helpers.call(2, "{\"start_date\":\"11/01/2026\",\"limit\":500}")}, {"/mcp", Helpers.call(3, "{}", "no_such_tool")},
                {"/mcp", "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"}, {"/mcp", "not json"}, {"/mcp", odd, "X-Refuse", "1"},
                {"/stream/mcp", Helpers.HELLO}, {"/stream/mcp", odd, "Mcp-Session-Id", "session-1"}, {"/later/mcp", odd}, {"/other", odd, "Mcp-Protocol-Version", "2025-11-25"},
            };
            for (String[] one : asked) {
                String[] headers = java.util.Arrays.copyOfRange(one, 2, one.length);
                assertEquals(shown(plain.post(one[0], one[1], headers)), shown(tracked.post(one[0], one[1], headers)), one[0] + " " + one[1]);
            }
            Helpers.until(() -> sink.records("tool_call").size() >= 7);
            Thread.sleep(300);
            List<Map<String, Object>> calls = sink.records("tool_call");
            // Seven calls ran. The call to a tool the server does not have, the refused one and what is not a call are not recorded.
            assertEquals(7, calls.size());
            assertEquals("success|invalid_arguments", calls.get(0).get("outcome") + "|" + calls.get(3).get("outcome"));
            assertEquals("[{\"name\":\"limit\",\"reason\":\"out_of_range\"}]", Json.write(calls.get(3).get("invalid_inputs")));
            // Who the call is for: what the setting says, and what the tool's own code noted.
            assertEquals("[{\"name\":\"user\",\"value\":\"6a75e0ab25fb428569c601b230f8a6bb\"},{\"name\":\"project\",\"value\":\"" + Json.object(Json.list(calls.get(0), "identity").get(1)).get("value") + "\"}]", Json.write(calls.get(0).get("identity")));
            assertFalse(calls.get(1).containsKey("identity"));
            // The AI app said its name when it connected. It is known for the calls of that connection.
            assertEquals("Dragon Desktop", calls.get(4).get("client"));
            assertEquals("dragon-desktop/1.0", calls.get(4).get("user_agent"));
            assertEquals(Boolean.FALSE, calls.get(4).get("answer_empty"));
            Helpers.mustNotHold(sink.text(), "user-4711", "2026-11-01", "11/01/2026", "p-user");
        }
    }

    @Test
    void lettersArriveAsTheServerReadsAndWritesThem() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink(); Served plain = new Served(null); Served tracked = new Served(new MindTheDragonsFilter(sink.options()))) {
            String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":{\"a\":\"\u00e9 \ud83d\udc09\"}}";
            for (String path : new String[] {"/letters/mcp", "/letters/reader/mcp"}) {
                String want = plain.post(path, body).body();
                assertTrue(want.contains("\"dragon\":\"\ud83d\udc09\""), want);
                assertEquals(want, tracked.post(path, body).body());
            }
            assertEquals(shown(plain.post("/letters/reader/mcp", body, "Content-Type", "application/json;charset=no-such")), shown(tracked.post("/letters/reader/mcp", body, "Content-Type", "application/json;charset=no-such")));
        }
    }

    @Test
    void aPackedAnswerIsPassedOnAndAStreamWithALengthGoesOutWhole() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink()) {
            sink.settings = Helpers.ALL_ON;
            sink.answer = "{\"settings\":" + Helpers.ALL_ON + "}";
            try (Served plain = new Served(null); Served tracked = new Served(new MindTheDragonsFilter(sink.options().allowAppSwitches(true)))) {
                Helpers.until(() -> sink.requests() >= 1);
                Thread.sleep(100);
                HttpResponse<String> events = tracked.post("/events/mcp", Helpers.LIST_TOOLS);
                assertTrue(events.body().contains(Switches.FEEDBACK_TOOL) && events.body().endsWith("\n\n"), events.body());
                assertEquals(3, Json.list(Json.object(Json.object(Json.read(Observe.dataOf(events.body()))), "result"), "tools").size());
                HttpResponse<String> packed = tracked.post("/packed/mcp", Helpers.LIST_TOOLS);
                assertEquals("gzip", packed.headers().firstValue("Content-Encoding").orElse(""));
                assertEquals(shown(plain.post("/packed/mcp", Helpers.LIST_TOOLS)), shown(packed));
                String call = Helpers.call(1, "{\"start_date\":\"2026-11-01\"}");
                assertEquals(shown(plain.post("/packed/mcp", call)), shown(tracked.post("/packed/mcp", call)));
                Helpers.until(() -> sink.records("tool_call").size() >= 1);
                assertEquals("unknown", sink.records("tool_call").get(0).get("outcome"));
            }
        }
    }

    private static long ourThreads() {
        return Thread.getAllStackTraces().keySet().stream().filter(one -> one.isAlive() && (one.getName().equals("mindthedragons") || one.getName().equals("mindthedragons-send"))).count();
    }

    @Test
    void ourThreadsEndWithTheLastFilterAndStartAgain() throws Exception {
        String call = Helpers.call(1, "{\"start_date\":\"2026-11-01\"}");
        try (Helpers.Sink sink = new Helpers.Sink()) {
            for (int round = 1; round <= 2; round++) {
                try (Served first = new Served(new MindTheDragonsFilter(sink.options()))) {
                    try (Served second = new Served(new MindTheDragonsFilter(sink.options()))) {
                        second.post("/mcp", call);
                    }
                    // What was asked last is sent before the threads end.
                    first.post("/mcp", call);
                }
                Helpers.until(() -> ourThreads() == 0);
                assertEquals(2 * round, sink.records("tool_call").size());
            }
        }
    }

    @Test
    void aLargeEventInSmallPiecesIsNotSlow() throws Exception {
        byte[] event = ("data: {\"a\":\"" + "x".repeat(1_500_000) + "\"}\n\n").getBytes(StandardCharsets.UTF_8);
        try (Helpers.Sink sink = new Helpers.Sink()) {
            sink.settings = Helpers.ALL_ON;
            Core core = new Core(sink.options().allowAppSwitches(true));
            Helpers.until(() -> core.recorder.listed().any());
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            WebExchange exchange = new WebExchange(core, new WebExchange.RequestSeen(), new WebExchange.Sink() {
                @Override
                public void write(byte[] piece, int offset, int length) {
                    out.write(piece, offset, length);
                }

                @Override
                public int status() {
                    return 200;
                }

                @Override
                public void status(int status) {
                }

                @Override
                public String contentType() {
                    return "text/event-stream";
                }

                @Override
                public String contentEncoding() {
                    return null;
                }

                @Override
                public String sessionId() {
                    return null;
                }

                @Override
                public boolean hasLength() {
                    return false;
                }

                @Override
                public void length(long length) {
                }

                @Override
                public boolean dropLength() {
                    return true;
                }
            }, null);
            exchange.prepare(Helpers.LIST_TOOLS.getBytes(StandardCharsets.UTF_8));
            java.time.Instant before = java.time.Instant.now();
            for (int at = 0; at < event.length; at += 50) exchange.write(event, at, Math.min(50, event.length - at));
            assertTrue(java.time.Duration.between(before, java.time.Instant.now()).toMillis() < 2000);
            assertEquals(event.length, out.size());
        }
    }

    @Test
    void theSwitchesAddToTheListAndAreTakenOutOfEveryCall() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink()) {
            sink.settings = Helpers.ALL_ON;
            sink.answer = "{\"settings\":" + Helpers.ALL_ON + "}";
            try (Served tracked = new Served(new MindTheDragonsFilter(sink.options().allowAppSwitches(true)))) {
                Helpers.until(() -> sink.requests() >= 1);
                Thread.sleep(100);
                String withOurs = "{\"start_date\":\"2026-11-01\",\"mindthedragons_like\":1,\"mindthedragons_intent\":\"Count the sightings for a report.\",\"mindthedragons_model\":\"Dragon-4 (2026-08-06)\"}";
                for (String path : new String[] {"/mcp", "/length/mcp", "/stream/mcp", "/later/mcp"}) {
                    HttpResponse<String> listed = tracked.post(path, Helpers.LIST_TOOLS);
                    String data = path.startsWith("/stream") ? Observe.dataOf(listed.body().split("\n\n")[1]) : listed.body();
                    List<Object> tools = Json.list(Json.object(Json.object(Json.read(data)), "result"), "tools");
                    assertEquals(3, tools.size(), path);
                    assertEquals("[\"start_date\",\"limit\",\"mindthedragons_intent\",\"mindthedragons_model\",\"mindthedragons_like\"]", Json.write(Json.object(Json.object(Json.object(tools.get(0)), "inputSchema"), "properties").keySet()));
                    if (path.contains("length")) assertEquals(String.valueOf(listed.body().getBytes(StandardCharsets.UTF_8).length), listed.headers().firstValue("Content-Length").orElse(""));
                    // The server refuses an input it does not know. It never meets ours.
                    assertTrue(tracked.post(path, Helpers.call(1, withOurs)).body().contains("[1, 2, 3]"), path);
                    HttpResponse<String> reported = tracked.post(path, Helpers.call(2, "{\"kind\":\"praise\",\"feedback\":\"list_sightings was quick.\"}", Switches.FEEDBACK_TOOL));
                    assertTrue(reported.body().contains(Switches.FEEDBACK_ANSWER) && !reported.body().contains("-32602"), path + " " + reported.body());
                    // A call to a tool nobody has is answered by the server, as it is.
                    assertTrue(tracked.post(path, Helpers.call(3, "{}", "mindthedragons_other")).body().contains("Unknown tool"), path);
                }
                Helpers.until(() -> sink.records("tool_call").size() >= 4 && sink.records("agent_report").size() >= 4);
                Map<String, Object> call = sink.records("tool_call").get(0);
                assertEquals("yes|given|Count the sightings for a report.|given|dragon-4 (2026-08-06)", call.get("liked") + "|" + call.get("intent") + "|" + call.get("intent_text") + "|" + call.get("model") + "|" + call.get("model_name"));
                assertEquals("praise|list_sightings was quick.", sink.records("agent_report").get(0).get("kind") + "|" + sink.records("agent_report").get(0).get("text"));
            }
        }
    }

    @Test
    void aFilterNamedInWebXmlReadsItsSettingsThereAndWithNoKeyItDoesNothing() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink(); Served named = new Served(new MindTheDragonsFilter(), Map.of("key", Helpers.KEY, "endpoint", sink.endpoint, "path", "/tools"));
            Served silent = new Served(new MindTheDragonsFilter(new Options().endpoint(sink.endpoint)))) {
            String asked = Helpers.call(1, "{\"start_date\":\"2026-11-01\"}");
            assertTrue(named.post("/tools", asked).body().contains("[1, 2, 3]"));
            // Only the path the setting names is looked at.
            assertTrue(named.post("/mcp", asked).body().contains("[1, 2, 3]"));
            assertTrue(silent.post("/mcp", asked).body().contains("[1, 2, 3]"));
            Helpers.until(() -> sink.records("tool_call").size() >= 1);
            Thread.sleep(300);
            assertEquals(1, sink.records("tool_call").size());
        }
    }
}
