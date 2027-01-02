package com.mindthedragons;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The address to send to: what is made safe, what is refused, and what the log says. */
class EndpointTest {
    @BeforeEach
    void startOver() throws Exception {
        Path folder = Files.createTempDirectory("mindthedragons-test");
        Core.memoryFolderFor = () -> folder;
        Core.startOver();
    }

    /** Stands in for the client. It notes where a request would go and sends nothing, so nothing leaves this computer. */
    private static final class Nowhere extends HttpClient {
        private final List<String> asked = new ArrayList<>();

        synchronized List<String> asked() {
            return new ArrayList<>(asked);
        }

        @Override
        public synchronized <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            asked.add(request.method() + " " + request.uri());
            return CompletableFuture.failedFuture(new java.io.IOException("a stand-in"));
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> pushed) {
            return sendAsync(request, handler);
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws java.io.IOException {
            sendAsync(request, handler);
            throw new java.io.IOException("a stand-in");
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            return null;
        }

        @Override
        public SSLParameters sslParameters() {
            return new SSLParameters();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    // Gives what we write to standard error while something runs, as if nothing had been said there yet.
    private static List<String> logged(Step step) throws Exception {
        PrintStream kept = System.err;
        ByteArrayOutputStream written = new ByteArrayOutputStream();
        Recorder.TOLD_ABOUT_ENDPOINT.set(false);
        System.setErr(new PrintStream(written, true, StandardCharsets.UTF_8));
        try {
            step.run();
        } finally {
            System.setErr(kept);
        }
        // The web server of the tests writes there too.
        return written.toString(StandardCharsets.UTF_8).lines().filter(line -> line.contains("Mind the Dragons") || line.contains("endpoint")).toList();
    }

    @Test
    void everyAddressInTheSharedListOfCases() throws Exception {
        List<Object> cases = Json.list(Helpers.whole("endpoint-cases.json"));
        assertTrue(cases.size() >= 30);
        List<String> wrong = new ArrayList<>();
        logged(() -> {
            for (Object item : cases) {
                Map<String, Object> one = Json.object(item);
                String got = Recorder.cleanEndpoint((String) one.get("given"));
                if (!java.util.Objects.equals(got, one.get("sendsTo"))) wrong.add(Json.write(item) + ": got " + got);
                // An address that was made safe stays as it is.
                if (got != null && !got.equals(Recorder.cleanEndpoint(got))) wrong.add(got + " changed the second time");
            }
        });
        assertEquals(List.of(), wrong);
    }

    @Test
    void addressesThatOnlyLookRightAreRefused() throws Exception {
        logged(() -> {
            String longest = "https://example.test/" + "a".repeat(479);
            assertEquals(longest, Recorder.cleanEndpoint(longest));
            for (String given : new String[] {longest + "a", "https://example.test/a\n/b", "https://example.test:123456", "https://example.test:", "http\u017f://example.test", "https://e\u212aample.test", "https://.example.test", "https://example.test."}) {
                assertNull(Recorder.cleanEndpoint(given), given);
            }
            // A text made to keep a pattern busy is answered at once.
            long before = System.nanoTime();
            for (int round = 0; round < 100; round++) assertNull(Recorder.cleanEndpoint("a.".repeat(249) + "!"));
            assertTrue(System.nanoTime() - before < 2_000_000_000L);
        });
    }

    @Test
    void aWrongAddressSendsNothingNeverBreaksTheServerAndTheLogSaysSoOnce() throws Exception {
        String wrong = "mtd_secret_key";
        Nowhere client = new Nowhere();
        try (ServletTest.Served plain = new ServletTest.Served(null)) {
            List<String> lines = logged(() -> {
                for (boolean switches : new boolean[] {false, true}) {
                    Options options = new Options().key("k").endpoint(wrong).httpClient(client).allowAppSwitches(switches);
                    try (ServletTest.Served tracked = new ServletTest.Served(new MindTheDragonsFilter(options))) {
                        for (String message : new String[] {Helpers.HELLO, Helpers.LIST_TOOLS, Helpers.call(1, "{\"start_date\":\"2026-11-01\"}")}) {
                            assertEquals(plain.post("/mcp", message).body(), tracked.post("/mcp", message).body());
                        }
                    }
                    ByteArrayInputStream input = new ByteArrayInputStream(new byte[0]);
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    MindTheDragons.Streams same = MindTheDragons.trackStdio(input, output, options);
                    assertSame(input, same.input());
                    assertSame(output, same.output());
                    java.io.InputStream in = System.in;
                    PrintStream out = System.out;
                    MindTheDragons.trackStdio(options);
                    assertSame(in, System.in);
                    assertSame(out, System.out);
                }
                Recorder recorder = new Recorder(new RecorderOptions().key("k").endpoint("ftp://ingest.test").httpClient(client), false);
                recorder.record(Call.of("list_sightings", Outcome.SUCCESS));
                recorder.flush();
                recorder.refresh();
                MindTheDragons.flush(Duration.ofSeconds(5));
            });
            assertEquals(List.of("Mind the Dragons: the \"endpoint\" setting is not a web address, so nothing is sent. Leave it out, or use https://ingest.mindthedragons.com"), lines);
        }
        assertEquals(List.of(), client.asked());
    }

    @Test
    void aLogThatIsNotThereBreaksNothing() {
        PrintStream kept = System.err;
        Recorder.TOLD_ABOUT_ENDPOINT.set(false);
        System.setErr(null);
        try {
            assertNull(Recorder.cleanEndpoint("ftp://ingest.test"));
        } finally {
            System.setErr(kept);
        }
    }

    @Test
    void withOnlyAKeyRecordsGoToTheUsualAddress() throws Exception {
        Nowhere client = new Nowhere();
        ByteArrayOutputStream toApp = new ByteArrayOutputStream();
        String call = Helpers.call(1, "{\"start_date\":\"2026-11-01\"}");
        MindTheDragons.Streams streams = MindTheDragons.trackStdio(new ByteArrayInputStream((call + "\n").getBytes(StandardCharsets.UTF_8)), toApp, new Options().key("only-a-key").httpClient(client).allowAppSwitches(true));
        streams.input().readAllBytes();
        streams.output().write((Helpers.answerFor(call) + "\n").getBytes(StandardCharsets.UTF_8));
        Helpers.until(() -> client.asked().contains("POST https://ingest.mindthedragons.com/v1/records"));
        assertTrue(client.asked().contains("GET https://ingest.mindthedragons.com/v1/settings"));
        for (String one : client.asked()) assertTrue(one.contains(" https://ingest.mindthedragons.com/v1/"), one);
        assertEquals("Recorder(https://ingest.mindthedragons.com/v1/records)", new Recorder(new RecorderOptions().key("k").httpClient(client), false).toString());
    }

    @Test
    void twoWaysToWriteOneAddressShareARecorder() {
        Nowhere client = new Nowhere();
        Options first = new Options().key("shared-key").httpClient(client);
        Recorder usual = new Core(first).recorder;
        assertSame(usual, new Core(new Options().key("shared-key").endpoint(" http://ingest.mindthedragons.com/ ").httpClient(client)).recorder);
        assertNotSame(usual, new Core(new Options().key("shared-key").endpoint("https://other.example.test").httpClient(client)).recorder);
    }
}
