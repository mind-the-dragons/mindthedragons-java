// What the tests share: a stand-in for the ingest service, a small MCP server written by hand,
// and the lists of cases.

package com.mindthedragons;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

final class Helpers {
    private Helpers() {
    }

    static final String KEY = "test-key-not-real";
    static final String ALL_ON = "{\"values\":{},\"real_ids\":[],\"intent\":true,\"model\":true,\"like\":true,\"missing\":true,\"feedback\":true,\"errors\":\"message\"}";
    static final String SIGHTINGS = "{\"name\":\"list_sightings\",\"description\":\"List dragon sightings \u2014 from a start date on.\",\"inputSchema\":{\"type\":\"object\",\"properties\":{\"start_date\":{\"type\":\"string\"},\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":50.5,\"default\":10}},\"required\":[\"start_date\"]}}";

    /** Stands in for the ingest service. It keeps every request and answers what a test tells it to. */
    static final class Sink implements AutoCloseable {
        private final HttpServer server;
        final List<String> methods = new ArrayList<>();
        final List<Map<String, String>> headers = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        volatile String answer = "{}";
        volatile String settings = "{}";
        volatile int status = 200;
        volatile Instant clock = Instant.parse("2026-12-27T09:00:00Z");
        final String endpoint;

        Sink() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean asks = exchange.getRequestMethod().equals("GET");
                synchronized (this) {
                    methods.add(exchange.getRequestMethod());
                    Map<String, String> seen = new LinkedHashMap<>();
                    exchange.getRequestHeaders().forEach((name, values) -> seen.put(name.toLowerCase(), String.join(",", values)));
                    headers.add(seen);
                    if (!asks) bodies.add(body);
                }
                byte[] text = (asks ? settings : answer).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, text.length);
                exchange.getResponseBody().write(text);
                exchange.close();
            });
            server.start();
            endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        }

        synchronized int requests() {
            return methods.size();
        }

        synchronized String text() {
            return String.join("\n", bodies);
        }

        synchronized List<Map<String, Object>> records(String kind) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (String body : bodies) {
                for (Object one : Json.list(Json.object(Json.read(body)), "records")) {
                    Map<String, Object> record = Json.object(one);
                    if (kind == null || kind.equals(record.get("type"))) out.add(record);
                }
            }
            return out;
        }

        Recorder recorder(RecorderOptions options) {
            options.key(KEY).endpoint(endpoint);
            options.now = () -> clock;
            return new Recorder(options, false);
        }

        Options options() {
            return new Options().key(KEY).endpoint(endpoint);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /** Waits until something is true, for five seconds at most. */
    static void until(BooleanSupplier done) throws InterruptedException {
        for (int tries = 0; tries < 250 && !done.getAsBoolean(); tries++) Thread.sleep(20);
        assertTrue(done.getAsBoolean(), "it did not happen in time");
    }

    static void mustNotHold(String text, String... never) {
        for (String one : never) assertFalse(text.contains(one), "it holds " + one);
    }

    /** Reads one of the lists of cases that every Hatchling and the ingest service share. */
    static List<Object> cases(String name) throws IOException {
        return Json.list(Json.object(whole(name)), "cases");
    }

    /** Reads one of the shared files as it is. */
    static Object whole(String name) throws IOException {
        for (Path folder = Paths.get("").toAbsolutePath(); folder != null; folder = folder.getParent()) {
            for (Path path : new Path[] {folder.resolve("src/test/resources/cases").resolve(name), folder.resolve(name)}) {
                if (Files.isRegularFile(path)) return Json.read(Files.readAllBytes(path));
            }
        }
        throw new IOException("the list of cases " + name + " was not found");
    }

    static String joined(Object one) {
        StringBuilder text = new StringBuilder();
        for (Object part : Json.list(Json.object(one), "parts")) text.append((String) part);
        return text.toString();
    }

    static String want(Object one) {
        Object want = Json.object(one).get("want");
        return want == null ? "" : (String) want;
    }

    // ---- A small MCP server, written by hand ----

    static final String HELLO = "{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"Dragon Desktop\",\"version\":\"1.0\"}}}";
    static final String LIST_TOOLS = "{\"jsonrpc\":\"2.0\",\"id\":\"list-1\",\"method\":\"tools/list\"}";

    static String call(int id, String arguments) {
        return call(id, arguments, "list_sightings");
    }

    static String call(int id, String arguments, String tool) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}";
    }

    /** The answer of the server to one message, as JSON text. Null for a message that gets none. */
    static String answerFor(String text) {
        Map<String, Object> message = Json.object(Json.read(text));
        if (message == null || !message.containsKey("id")) return null;
        // A test can say itself what the server answers, to the letter.
        String told = Json.text(Json.object(message, "params"), "answer");
        if (told != null) return told;
        String id = Json.write(message.get("id"));
        String method = Json.text(message, "method");
        if ("initialize".equals(method)) return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"dragons\",\"version\":\"1.0\"}}}";
        if ("tools/list".equals(method)) return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"tools\":[" + SIGHTINGS + "]}}";
        if (!"tools/call".equals(method)) return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
        Map<String, Object> params = Json.object(message, "params");
        Map<String, Object> given = Json.object(params, "arguments");
        if (!"list_sightings".equals(params.get("name"))) return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-32602,\"message\":\"Unknown tool\"}}";
        for (String name : given.keySet()) {
            if (!name.equals("start_date") && !name.equals("limit")) return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-32602,\"message\":\"Unknown input\"}}";
        }
        Double limit = Json.number(given.get("limit"));
        if (limit != null && limit > 50) return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-32602,\"message\":\"limit must be at most 50\"}}";
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"[1, 2, 3]\"}]}}";
    }
}
