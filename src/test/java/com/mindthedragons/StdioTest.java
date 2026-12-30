package com.mindthedragons;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class StdioTest {
    @BeforeEach
    void startOver() throws Exception {
        Path folder = Files.createTempDirectory("mindthedragons-test");
        Core.memoryFolderFor = () -> folder;
        Core.startOver();
    }

    @Test
    void aServerOverStandardInputAndOutput() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink()) {
            sink.settings = Helpers.ALL_ON;
            sink.answer = "{\"settings\":" + Helpers.ALL_ON + "}";
            Options options = sink.options().allowAppSwitches(true).identify(() -> Identity.user("user-4711"));
            PipedOutputStream app = new PipedOutputStream();
            ByteArrayOutputStream toApp = new ByteArrayOutputStream();
            MindTheDragons.Streams streams = MindTheDragons.trackStdio(new PipedInputStream(app, 1 << 20), toApp, options);
            Helpers.until(() -> sink.requests() >= 1);
            // A hand-written server that reads a line, answers a line.
            Thread server = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(streams.input(), StandardCharsets.UTF_8)); OutputStream output = streams.output()) {
                    for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                        String answer = Helpers.answerFor(line);
                        if (answer == null) continue;
                        byte[] text = answer.getBytes(StandardCharsets.UTF_8);
                        // The answer is written in two pieces, as it can be.
                        output.write(text, 0, 10);
                        output.write(text, 10, text.length - 10);
                        output.write('\n');
                        output.flush();
                    }
                } catch (Exception problem) {
                    throw new IllegalStateException(problem);
                }
            });
            server.start();
            for (String message : new String[] {
                Helpers.HELLO, Helpers.LIST_TOOLS,
                Helpers.call(1, "{\"start_date\":\"2026-11-01\",\"mindthedragons_like\":1}"),
                Helpers.call(2, "{\"start_date\":\"11/01/2026\",\"limit\":500}"),
                Helpers.call(3, "{\"needed\":\"A map of the sightings.\"}", Switches.MISSING_TOOL),
            }) app.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            app.close();
            server.join(5000);
            String[] got = toApp.toString(StandardCharsets.UTF_8).trim().split("\n");
            assertEquals(5, got.length);
            List<Object> tools = Json.list(Json.object(Json.object(Json.read(got[1])), "result"), "tools");
            assertEquals(3, tools.size());
            assertTrue(Json.object(Json.object(Json.object(tools.get(0)), "inputSchema"), "properties").containsKey(Filters.LIKE_INPUT));
            assertTrue(got[2].contains("[1, 2, 3]"));
            assertTrue(got[3].contains("-32602"));
            assertTrue(got[4].contains(Switches.MISSING_ANSWER));
            Helpers.until(() -> sink.records("tool_call").size() >= 2 && sink.records("agent_report").size() >= 1);
            List<Map<String, Object>> calls = sink.records("tool_call");
            assertEquals(2, calls.size());
            assertEquals("success|yes|Dragon Desktop", calls.get(0).get("outcome") + "|" + calls.get(0).get("liked") + "|" + calls.get(0).get("client"));
            assertEquals("invalid_arguments", calls.get(1).get("outcome"));
            assertEquals("[{\"name\":\"limit\",\"reason\":\"out_of_range\"}]", Json.write(calls.get(1).get("invalid_inputs")));
            assertEquals("[{\"name\":\"user\",\"value\":\"6a75e0ab25fb428569c601b230f8a6bb\"}]", Json.write(calls.get(0).get("identity")));
            assertEquals("A map of the sightings.", sink.records("agent_report").get(0).get("text"));
            Helpers.mustNotHold(sink.text(), "user-4711", "2026-11-01", "11/01/2026");

            // A server that starts again lists what the switches add at once: it remembers them.
            Core.startOver();
            sink.status = 500;
            ByteArrayOutputStream again = new ByteArrayOutputStream();
            MindTheDragons.Streams second = MindTheDragons.trackStdio(new ByteArrayInputStream((Helpers.LIST_TOOLS + "\n").getBytes(StandardCharsets.UTF_8)), again, options);
            String line = new String(second.input().readAllBytes(), StandardCharsets.UTF_8);
            second.output().write((Helpers.answerFor(line) + "\n").getBytes(StandardCharsets.UTF_8));
            assertTrue(again.toString(StandardCharsets.UTF_8).contains(Switches.FEEDBACK_TOOL));
        }
    }

    @Test
    void withoutTheSwitchesEveryLineGoesByAsItIs() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink()) {
            byte[] sent = (Helpers.HELLO + "\r\n" + Helpers.LIST_TOOLS + "\n" + Helpers.call(1, "{ \"start_date\" : \"2026-11-01\" , \"n\":1.0000000000000000001}") + "\nno line end").getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream toApp = new ByteArrayOutputStream();
            MindTheDragons.Streams streams = MindTheDragons.trackStdio(new ByteArrayInputStream(sent), toApp, sink.options());
            assertArrayEquals(sent, streams.input().readAllBytes());
            String answers = Helpers.answerFor(Helpers.LIST_TOOLS) + "\n" + Helpers.answerFor(Helpers.call(1, "{\"start_date\":\"2026-11-01\"}")) + "\r\n";
            streams.output().write(answers.getBytes(StandardCharsets.UTF_8));
            assertEquals(answers, toApp.toString(StandardCharsets.UTF_8));
            Helpers.until(() -> sink.records("tool_call").size() >= 1);
            assertEquals("Dragon Desktop", sink.records("tool_call").get(0).get("client"));
            assertEquals(Boolean.FALSE, sink.records("tool_call").get(0).get("answer_empty"));
            assertEquals("3", Json.write(sink.records("tool_call").get(0).get("answer_items")));
            // With no key it hands back what it was given.
            ByteArrayInputStream in = new ByteArrayInputStream(sent);
            MindTheDragons.Streams same = MindTheDragons.trackStdio(in, toApp, new Options().endpoint(sink.endpoint));
            assertSame(in, same.input());
            assertSame(toApp, same.output());
        }
    }

    @Test
    void aServerThatAsksFirstWhetherThereIsAnythingToReadHearsOfALine() throws Exception {
        try (Helpers.Sink sink = new Helpers.Sink()) {
            PipedOutputStream app = new PipedOutputStream();
            java.io.InputStream input = MindTheDragons.trackStdio(new PipedInputStream(app, 1 << 16), new ByteArrayOutputStream(), sink.options()).input();
            assertEquals(0, input.available());
            // Half a line cannot be read yet. Two lines can, one after the other.
            app.write("{\"a\":".getBytes(StandardCharsets.UTF_8));
            assertEquals(0, input.available());
            app.write("1}\n{}\nrest".getBytes(StandardCharsets.UTF_8));
            assertEquals(8, input.available());
            assertEquals("{\"a\":1}\n", new String(input.readNBytes(8), StandardCharsets.UTF_8));
            assertEquals(3, input.available());
            assertEquals("{}\n", new String(input.readNBytes(3), StandardCharsets.UTF_8));
            assertEquals(0, input.available());
            app.close();
            assertEquals("rest", new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void systemOutWritesLettersTheWayItDidBefore() throws Exception {
        java.io.InputStream in = System.in;
        java.io.PrintStream out = System.out;
        ByteArrayOutputStream toApp = new ByteArrayOutputStream();
        try (Helpers.Sink sink = new Helpers.Sink()) {
            // Before Java 18 a stream does not say how it writes letters. Then the setting for System.out counts.
            boolean says = Runtime.version().feature() >= 18;
            java.nio.charset.Charset charset = says ? StandardCharsets.ISO_8859_1 : java.nio.charset.Charset.forName(System.getProperty("sun.stdout.encoding", java.nio.charset.Charset.defaultCharset().name()));
            System.setOut(new java.io.PrintStream(toApp, true, charset));
            MindTheDragons.trackStdio(sink.options());
            System.out.print("\u00e9\n");
            assertArrayEquals("\u00e9\n".getBytes(charset), toApp.toByteArray());
        } finally {
            System.setIn(in);
            System.setOut(out);
        }
    }

    @Test
    void whatWaitsIsLimitedInBytes() throws Exception {
        java.util.concurrent.CountDownLatch busy = new java.util.concurrent.CountDownLatch(1);
        int large = (int) (Core.Work.MAX_WAITING_BYTES / 2);
        try {
            assertTrue(Core.Work.later(0, () -> {
                try {
                    busy.await();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertTrue(Core.Work.later(large, () -> { }));
            assertTrue(Core.Work.later(large - 1000, () -> { }));
            // The newest one is dropped, and a small one still fits.
            assertEquals(false, Core.Work.later(2000, () -> { }));
            assertTrue(Core.Work.later(10, () -> { }));
        } finally {
            busy.countDown();
        }
        Core.Work.drain(java.time.Duration.ofSeconds(5));
        assertTrue(Core.Work.later(large, () -> { }));
    }
}
