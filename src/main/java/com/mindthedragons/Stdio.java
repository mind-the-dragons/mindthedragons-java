// The one line for a server that is not reached over the web: one that talks over standard input
// and output, or over any other pair of streams.
//
// MCP writes one message on each line there. The streams that trackStdio hands back pass every
// line on as it is, and keep a copy of what went by. With the switches allowed, a line that holds
// something of ours is written out again without it.

package com.mindthedragons;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class Stdio {
    private Stdio() {
    }

    // A line longer than this is passed on and not looked at.
    private static final int MAX_LINE = 1024 * 1024;

    // One request that waits for its answer.
    private static final class Waiting {
        final String method;
        final Map<String, Object> params;
        final Instant started;
        final Switches.Asked noted;

        Waiting(String method, Map<String, Object> params, Instant started, Switches.Asked noted) {
            this.method = method;
            this.params = params;
            this.started = started;
            this.noted = noted;
        }
    }

    // Where a line's own text ends: before its line end.
    private static int textEnd(byte[] line, int length) {
        int end = length;
        while (end > 0 && (line[end - 1] == '\n' || line[end - 1] == '\r')) end--;
        return end;
    }

    private static byte[] joined(byte[] text, byte[] line, int from, int to) {
        byte[] out = Arrays.copyOf(text, text.length + to - from);
        System.arraycopy(line, from, out, text.length, to - from);
        return out;
    }

    static final class Session {
        private final Core core;
        // The name the AI app gave when it connected, and the requests that wait for their answer,
        // by id. Both are only touched on the Hatchling's thread.
        private String client;
        private Map<String, Waiting> waiting = new HashMap<>();
        // What the switches noted about requests whose answer has to be looked at before it goes out.
        private final List<Switches.Asked> held = new ArrayList<>();

        Session(Core core) {
            this.core = core;
        }

        /** Looks at one line the server is about to read, and gives the line to hand to the server. */
        byte[] took(byte[] line) {
            // Whatever goes wrong here, the server gets the line as it arrived.
            try {
                if (line.length > MAX_LINE) return line;
                Instant started = Instant.now();
                int end = textEnd(line, line.length);
                byte[] text = Arrays.copyOf(line, end);
                byte[] out = line;
                Switches.Asked noted = null;
                if (core.switches) {
                    core.hear();
                    Switches.Prepared prepared = Switches.prepare(text, core.tools);
                    noted = prepared.noted;
                    if (prepared.next != null) {
                        text = prepared.next;
                        out = joined(text, line, end, line.length);
                    }
                    if (noted != null && noted.waits(core.recorder.listed())) {
                        synchronized (held) {
                            held.add(noted);
                        }
                    }
                }
                byte[] kept = text;
                Switches.Asked about = noted;
                Core.Work.later(kept.length, () -> sawRequest(kept, about, started));
                return out;
            } catch (RuntimeException | StackOverflowError problem) {
                return line;
            }
        }

        // Runs on the Hatchling's thread.
        private void sawRequest(byte[] text, Switches.Asked noted, Instant started) {
            for (Map<String, Object> message : Observe.readMessages(new String(text, StandardCharsets.UTF_8))) {
                Map<String, Object> params = Json.object(message, "params");
                if (params == null) params = new HashMap<>();
                String method = Json.text(message, "method");
                if ("initialize".equals(method)) {
                    // The AI app says its name once, when it connects.
                    String name = Json.text(Json.object(params, "clientInfo"), "name");
                    if (name != null) client = name;
                    continue;
                }
                String key = Observe.idKey(message.get("id"));
                if (key.isEmpty() || !("tools/call".equals(method) || "tools/list".equals(method))) continue;
                // Past that many calls without an answer, the calls that wait are forgotten.
                if (waiting.size() >= 1000) waiting = new HashMap<>();
                waiting.put(key, new Waiting(method, params, started, noted));
            }
        }

        /** Looks at one line the server wrote, and gives the line to send. */
        byte[] gave(byte[] line) {
            // Whatever goes wrong here, the AI app gets the line as the server wrote it.
            try {
                Instant finished = Instant.now();
                int end = textEnd(line, line.length);
                if (end == 0 || line.length > MAX_LINE) return line;
                // The line as the server wrote it is what is looked at afterwards.
                byte[] kept = Arrays.copyOf(line, end);
                byte[] out = line;
                List<Switches.Asked> all;
                synchronized (held) {
                    all = new ArrayList<>(held);
                }
                if (!all.isEmpty()) {
                    byte[] text = kept;
                    for (Switches.Asked noted : all) {
                        byte[] next = noted.adjust(text, core.recorder.listed(), core.tools, core.recorder);
                        if (next != null) {
                            text = next;
                            out = joined(text, line, end, line.length);
                        }
                        if (noted.done()) {
                            synchronized (held) {
                                held.remove(noted);
                            }
                        }
                    }
                }
                Core.Work.later(kept.length, () -> sawAnswer(kept, finished));
                return out;
            } catch (RuntimeException | StackOverflowError problem) {
                return line;
            }
        }

        // Runs on the Hatchling's thread.
        private void sawAnswer(byte[] text, Instant finished) {
            boolean recorded = false;
            for (Map<String, Object> answer : Observe.readMessages(new String(text, StandardCharsets.UTF_8))) {
                String key = Observe.idKey(answer.get("id"));
                Waiting request = waiting.get(key);
                if (key.isEmpty() || request == null || !Observe.hasAnswer(answer)) continue;
                waiting.remove(key);
                Map<String, Object> result = Json.object(answer, "result");
                if (request.method.equals("tools/list")) {
                    if (result != null) core.tools.learn(request.params, result);
                    continue;
                }
                Observe.CallSeen seen = new Observe.CallSeen();
                seen.params = request.params;
                seen.result = result;
                seen.rpcError = Json.object(answer, "error");
                seen.duration = Duration.between(request.started, finished);
                seen.calledAt = request.started;
                seen.client = client;
                seen.identity = Core.whoIs(core.options.identify);
                Map<String, Object> taken = request.noted == null ? null : request.noted.taken(key);
                Switches.Report told = request.noted == null ? null : request.noted.told(key);
                if (core.finish(seen, taken, told)) recorded = true;
            }
            if (recorded) core.recorder.sendSoon();
        }
    }

    /** What the server reads from: every line as it arrived, unless something of ours was taken out of it. */
    static final class Input extends InputStream {
        private final Session session;
        private final InputStream from;
        private final byte[] chunk = new byte[64 * 1024];
        private int chunkAt;
        private int chunkEnd;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private byte[] ready = new byte[0];
        private int readyAt;
        private boolean ended;

        Input(Session session, InputStream from) {
            this.session = session;
            this.from = from;
        }

        // Fills "ready" with the next line, when all of it was read already.
        private boolean line() {
            int start = chunkAt;
            while (chunkAt < chunkEnd && chunk[chunkAt] != '\n') chunkAt++;
            boolean whole = chunkAt < chunkEnd;
            if (whole) chunkAt++;
            line.write(chunk, start, chunkAt - start);
            if (whole) hand();
            return whole;
        }

        private void hand() {
            ready = session.took(line.toByteArray());
            readyAt = 0;
            line.reset();
        }

        // Fills "ready" with the next line. False at the end of the input.
        private boolean next() throws IOException {
            while (!line()) {
                // What has arrived of a line is handed on only when the line is complete, or the input ends.
                if (!ended && more()) continue;
                if (line.size() == 0) return false;
                hand();
                return true;
            }
            return true;
        }

        // Reads what comes next. False at the end of the input.
        private boolean more() throws IOException {
            int count = from.read(chunk, 0, chunk.length);
            chunkAt = 0;
            chunkEnd = Math.max(count, 0);
            ended = count < 0;
            return !ended;
        }

        @Override
        public synchronized int read() throws IOException {
            if (readyAt >= ready.length && !next()) return -1;
            return ready[readyAt++] & 0xff;
        }

        @Override
        public synchronized int read(byte[] to, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (readyAt >= ready.length && !next()) return -1;
            int count = Math.min(length, ready.length - readyAt);
            System.arraycopy(ready, readyAt, to, offset, count);
            readyAt += count;
            return count;
        }

        @Override
        public synchronized int available() throws IOException {
            // A server may ask first whether there is anything to read. A line that has arrived counts.
            while (readyAt >= ready.length && !line()) if (ended || from.available() <= 0 || !more()) return 0;
            return ready.length - readyAt;
        }

        @Override
        public void close() throws IOException {
            from.close();
        }
    }

    /** What the server writes to: every line as it wrote it, unless it is one the switches look at. */
    static final class Output extends OutputStream {
        private final Session session;
        private final OutputStream to;
        private final ByteArrayOutputStream partial = new ByteArrayOutputStream();

        Output(Session session, OutputStream to) {
            this.session = session;
            this.to = to;
        }

        @Override
        public void write(int one) throws IOException {
            write(new byte[] {(byte) one}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] from, int offset, int length) throws IOException {
            int start = offset;
            int end = offset + length;
            for (int at = offset; at < end; at++) {
                if (from[at] != '\n') continue;
                partial.write(from, start, at + 1 - start);
                start = at + 1;
                byte[] line = partial.toByteArray();
                partial.reset();
                to.write(session.gave(line));
            }
            if (start < end) partial.write(from, start, end - start);
            // A line this long is not looked at. What has arrived of it goes out, and so does the rest.
            if (partial.size() > MAX_LINE) {
                partial.writeTo(to);
                partial.reset();
            }
        }

        @Override
        public synchronized void flush() throws IOException {
            to.flush();
        }

        @Override
        public synchronized void close() throws IOException {
            try {
                if (partial.size() > 0) {
                    partial.writeTo(to);
                    partial.reset();
                }
            } finally {
                to.close();
            }
        }
    }
}
