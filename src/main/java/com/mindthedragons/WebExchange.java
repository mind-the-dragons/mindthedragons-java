// One request to a server on the web and its answer, as they went by.
//
// This file knows nothing about the web server the customer uses. The filter hands it the bytes
// of the request as the server reads them and the bytes of the answer as the server writes them.
// Everything is passed on at once, and a copy is kept. With the switches allowed, an answer is
// held back only when it is a list of tools, the server's introduction or the answer to a call
// to an added tool.

package com.mindthedragons;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

final class WebExchange {
    /** Where the answer goes out: the customer's web server. */
    interface Sink {
        void write(byte[] piece, int offset, int length) throws IOException;

        int status();

        void status(int status);

        String contentType();

        String contentEncoding();

        String sessionId();

        boolean hasLength();

        void length(long length);

        /** Takes back the length the server gave. It says whether the answer now has none. */
        boolean dropLength();
    }

    /** What is kept of the request itself: a few plain texts, read before the server runs. */
    static final class RequestSeen {
        String userAgent;
        String vendorClient;
        String sessionId;
        String address;
    }

    // A request larger than this is not recorded. An answer is read up to this size.
    static final int MAX_REQUEST_BYTES = 256 * 1024;
    static final int MAX_WATCHED_ANSWER = 2 * 1024 * 1024;
    // With the switches allowed, a request up to this size is read before the server runs. A larger one is passed on as it arrived.
    static final int MAX_SWITCH_REQUEST = 1024 * 1024;
    // How many connections' AI app names are remembered.
    private static final int MAX_REMEMBERED_APPS = 2000;

    private final Core core;
    private final RequestSeen request;
    private final Sink sink;
    private final Supplier<Identity> whoIs;
    private final Instant started = Instant.now();

    final MindTheDragons.Note note = new MindTheDragons.Note();

    private final Object lock = new Object();
    private final ByteArrayOutputStream asked = new ByteArrayOutputStream();
    private boolean tooLarge;
    private int status;
    private volatile boolean stream;
    private String session = "";
    private final ByteArrayOutputStream answered = new ByteArrayOutputStream();
    private boolean answeredFull;
    // The server packed the answer (gzip, for example). Its bytes are passed on and not looked at.
    private boolean packed;
    private boolean recorded;
    private boolean identified;
    private Identity identity;

    // What the switches noted about the request, and the answer while it is held back to be looked
    // at. They are only touched by the thread that writes the answer, under "writing".
    private final Object writing = new Object();
    private Switches.Asked switched;
    private boolean holding;
    private boolean begun;
    private boolean eager;
    private Held held = new Held();
    // How much of what is held was already searched for the end of an event.
    private int searched;

    // What is held of an answer. It can be looked at without a copy.
    private static final class Held extends ByteArrayOutputStream {
        byte[] bytes() {
            return buf;
        }

        // The last sign that is not a space or a line end. 0 when there is none.
        byte lastSign() {
            int end = count;
            while (end > 0 && (buf[end - 1] == ' ' || buf[end - 1] == '\n' || buf[end - 1] == '\r' || buf[end - 1] == '\t')) end--;
            return end == 0 ? 0 : buf[end - 1];
        }
    }

    WebExchange(Core core, RequestSeen request, Sink sink, Supplier<Identity> whoIs) {
        this.core = core;
        this.request = request;
        this.sink = sink;
        this.whoIs = whoIs;
    }

    /** Whether the answer waits, because it is looked at before it goes out and is not a stream. */
    boolean holdsStart() {
        synchronized (writing) {
            return holding && !stream;
        }
    }

    // ---- The request ----

    /**
     * Looks at the whole request before the server runs, with the switches allowed, so that what a
     * switch added to a call can be taken out of it. It gives the request to hand to the server:
     * null for the bytes that arrived.
     */
    byte[] prepare(byte[] body) {
        byte[] next = null;
        Switches.Asked noted = null;
        try {
            Switches.Prepared prepared = Switches.prepare(body, core.tools);
            next = prepared.next;
            noted = prepared.noted;
        } catch (RuntimeException | StackOverflowError problem) {
            next = null;
            noted = null;
        }
        byte[] handed = next == null ? body : next;
        synchronized (lock) {
            if (handed.length > MAX_REQUEST_BYTES) tooLarge = true;
            else asked.write(handed, 0, handed.length);
        }
        synchronized (writing) {
            switched = noted;
            try {
                holding = noted != null && noted.waits(core.recorder.listed());
            } catch (RuntimeException problem) {
                holding = false;
            }
        }
        return next;
    }

    /** The request is too large to look at. It is handed on as it arrived and not recorded. */
    void tooLarge() {
        synchronized (lock) {
            tooLarge = true;
        }
    }

    /** Keeps a copy of a piece of the request that the server just read. */
    void took(byte[] piece, int offset, int length) {
        try {
            synchronized (lock) {
                if (tooLarge) return;
                if (asked.size() + length > MAX_REQUEST_BYTES) {
                    tooLarge = true;
                    asked.reset();
                    return;
                }
                asked.write(piece, offset, length);
            }
        } catch (RuntimeException problem) {
            // Never the server's problem.
        }
    }

    // ---- The answer ----

    // Notes how the answer starts, the first time the server writes it.
    private void begin() {
        if (begun) return;
        begun = true;
        int code = 200;
        boolean events = false;
        boolean closed = false;
        String type = "";
        try {
            String encoding = sink.contentEncoding() == null ? "" : sink.contentEncoding().trim().toLowerCase(Locale.ROOT);
            closed = !encoding.isEmpty() && !encoding.equals("identity");
            code = sink.status();
            type = sink.contentType() == null ? "" : sink.contentType().toLowerCase(Locale.ROOT);
            events = type.contains("text/event-stream");
            String id = sink.sessionId();
            synchronized (lock) {
                status = code;
                packed = closed;
                session = Recorder.cut(id == null ? "" : id, 200);
            }
        } catch (RuntimeException problem) {
            // What cannot be read is left as it is.
        }
        stream = events;
        // An answer is only ever changed when the server sent it as plain JSON or as a stream, not
        // packed, and with a status that says the request itself was taken: 200, or the 400 or 404
        // some servers give a call to a tool they do not have. Anything else goes out as it is.
        if (!holding) return;
        try {
            boolean taken = code == 200 || (!events && (code == 400 || code == 404));
            if (closed || !taken || !(events || type.contains("json"))) holding = false;
            // An event can go out longer or shorter than the server wrote it. When the length cannot
            // be taken back, the stream goes out as it is.
            else if (events && sink.hasLength() && !sink.dropLength()) holding = false;
        } catch (RuntimeException problem) {
            holding = false;
        }
    }

    /** Takes a piece of the answer the server wrote, and passes it on. */
    void write(byte[] piece, int offset, int length) throws IOException {
        synchronized (writing) {
            begin();
            if (!holding) {
                // The answer goes out first.
                sink.write(piece, offset, length);
                gave(piece, offset, length);
                return;
            }
            // The answer is looked at first, and only then noted, so that what was done with it is
            // known when it is read afterwards.
            try {
                hold(piece, offset, length);
            } finally {
                gave(piece, offset, length);
            }
        }
    }

    // Keeps a piece of an answer that is looked at before it goes out. A stream goes out event by
    // event, each one as soon as it is complete. Anything else goes out whole at the end.
    private void hold(byte[] piece, int offset, int length) throws IOException {
        held.write(piece, offset, length);
        if (held.size() > MAX_WATCHED_ANSWER) {
            release();
            return;
        }
        if (!stream) {
            if (eager) sendIfWhole();
            return;
        }
        while (holding) {
            byte[] first;
            boolean finished;
            try {
                first = firstEvent();
                if (first == null) return;
                finished = switched == null || switched.done();
            } catch (RuntimeException | StackOverflowError problem) {
                first = null;
                finished = true;
            }
            if (first != null) sink.write(first, 0, first.length);
            if (finished) release();
        }
    }

    // Takes the first complete event out of what is held, as it goes out. Null when none has all arrived.
    private byte[] firstEvent() {
        byte[] all = held.bytes();
        int size = held.size();
        int end = eventEndIn(all, searched, size);
        if (end < 0) {
            // What was searched is not searched again. The end of an event has four signs at most.
            searched = Math.max(0, size - 3);
            return null;
        }
        searched = 0;
        byte[] first = adjustEvent(Arrays.copyOf(all, end));
        held = new Held();
        held.write(all, end, size - end);
        return first;
    }

    /** Sends what is held as the server wrote it, and stops holding. */
    void release() throws IOException {
        synchronized (writing) {
            if (!holding) return;
            holding = false;
            if (held.size() == 0) return;
            byte[] body = held.toByteArray();
            held = new Held();
            sink.write(body, 0, body.length);
        }
    }

    /** Forgets what is held: the server took back what it had written. */
    void reset() {
        synchronized (writing) {
            held = new Held();
            searched = 0;
            synchronized (lock) {
                answered.reset();
                answeredFull = false;
            }
        }
    }

    // Gives one event of a stream as it goes out: byte for byte as the server wrote it, unless it
    // is the answer to a request for the list of tools or the introduction, or to a call to an added tool.
    private byte[] adjustEvent(byte[] one) {
        try {
            String text = new String(one, StandardCharsets.UTF_8);
            String data = Observe.dataOf(text);
            if (data == null || switched == null) return one;
            byte[] next = switched.adjust(data.getBytes(StandardCharsets.UTF_8), core.recorder.listed(), core.tools, core.recorder);
            if (next == null) return one;
            String ending = text.contains("\r\n") ? "\r\n" : text.contains("\r") ? "\r" : "\n";
            List<String> written = new ArrayList<>();
            boolean placed = false;
            for (String line : text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
                if (!line.startsWith("data:")) written.add(line);
                else if (!placed) {
                    written.add("data: " + new String(next, StandardCharsets.UTF_8));
                    placed = true;
                }
            }
            return String.join(ending, written).getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException | StackOverflowError problem) {
            return one;
        }
    }

    /**
     * Says where the first event of an event stream ends: just after its empty line. -1 when it has
     * not all arrived. It looks from "from" on.
     */
    static int eventEndIn(byte[] text, int from, int length) {
        for (int at = from; at < length; at++) {
            byte sign = text[at];
            if (sign != '\n' && sign != '\r') continue;
            // The end of a line: a line feed, a carriage return, or the two together.
            int next = at + 1;
            if (sign == '\r') {
                if (next >= length) return -1;
                if (text[next] == '\n') next++;
            }
            if (next >= length) return -1;
            if (text[next] == '\n') return next + 1;
            if (text[next] == '\r') {
                if (next + 1 >= length) return -1;
                return text[next + 1] == '\n' ? next + 2 : next + 1;
            }
            at = next - 1;
        }
        return -1;
    }

    /**
     * From here on the server may finish the answer without telling us. So an answer that is held
     * whole goes out as soon as all of it has arrived.
     */
    void finishesUnseen() throws IOException {
        synchronized (writing) {
            eager = true;
            if (holding && !stream && begun) sendIfWhole();
        }
    }

    /**
     * The server asked for what it wrote to go out now. An answer that is held whole goes out once
     * all of it has arrived. It says whether the server's wish is passed on: not while the answer is held.
     */
    boolean flushing() throws IOException {
        synchronized (writing) {
            begin();
            if (!holding || stream) return true;
            sendIfWhole();
            return !holding;
        }
    }

    // Sends an answer that is held whole when what is held is one complete JSON text: nothing more can follow it.
    private void sendIfWhole() throws IOException {
        byte last = held.lastSign();
        if (last != '}' && last != ']') return;
        boolean whole;
        try {
            whole = Json.read(held.toByteArray()) != Json.FAILED;
        } catch (RuntimeException problem) {
            whole = false;
        }
        if (whole) send();
    }

    /**
     * Sends an answer that was held back whole, once the server has finished: as the server wrote
     * it, unless it holds the answer to a request for the list of tools or the introduction, or to
     * a call to an added tool.
     */
    void send() throws IOException {
        synchronized (writing) {
            if (!holding) return;
            holding = false;
            byte[] body = held.toByteArray();
            held = new Held();
            // What is left of a stream is an event that never ended. It goes out as it is.
            if (!stream) body = whole(body);
            if (body.length > 0) sink.write(body, 0, body.length);
        }
    }

    // Gives an answer that was held back whole as it goes out.
    private byte[] whole(byte[] body) {
        try {
            int code = sink.status();
            String type = sink.contentType() == null ? "" : sink.contentType().toLowerCase(Locale.ROOT);
            byte[] text = new String(body, StandardCharsets.UTF_8).trim().getBytes(StandardCharsets.UTF_8);
            if (!type.contains("json") || text.length == 0 || switched == null) return body;
            // A server that refused the request lists nothing and introduces nothing. Only the refusal of a call to an added tool is looked at.
            Recorder.SwitchesOn on = code == 200 ? core.recorder.listed() : Recorder.SwitchesOn.NONE;
            byte[] next = switched.adjust(text, on, core.tools, core.recorder);
            if (next == null) return body;
            if (sink.hasLength()) sink.length(next.length);
            // The agent gets the answer of the added tool, so the request counts as taken.
            if (code != 200) sink.status(200);
            return next;
        } catch (RuntimeException | StackOverflowError problem) {
            return body;
        }
    }

    private static boolean holds(byte[] piece, int offset, int length, String what) {
        byte[] wanted = what.getBytes(StandardCharsets.US_ASCII);
        outer:
        for (int at = offset; at + wanted.length <= offset + length; at++) {
            for (int i = 0; i < wanted.length; i++) if (piece[at + i] != wanted[i]) continue outer;
            return true;
        }
        return false;
    }

    // Notes a piece of the answer that the server wrote.
    private void gave(byte[] piece, int offset, int length) {
        try {
            boolean look;
            synchronized (lock) {
                if (recorded || tooLarge || packed) return;
                if (!answeredFull) {
                    if (answered.size() + length > MAX_WATCHED_ANSWER) answeredFull = true;
                    else answered.write(piece, offset, length);
                }
                // A server may keep a streamed answer open after the result has been sent. The call is
                // over when the result arrives, so a piece of the stream that can hold a result is
                // looked at then.
                look = stream && (holds(piece, offset, length, "\"result\"") || holds(piece, offset, length, "\"error\""));
            }
            if (!look) return;
            Instant finished = Instant.now();
            askWhoIs();
            Core.Work.later(size(), () -> look(finished, false));
        } catch (RuntimeException problem) {
            // Never the server's problem.
        }
    }

    // Asks the customer's identify who the call is for, once, while the request is still there. It
    // is asked only for a request that calls a tool, and only after the answer was written.
    private void askWhoIs() {
        synchronized (lock) {
            if (identified) return;
            identified = true;
            if (whoIs == null || tooLarge) return;
            byte[] all = asked.toByteArray();
            if (!holds(all, 0, all.length, "tools/call")) return;
        }
        Identity said = null;
        try {
            said = whoIs.get();
        } catch (Throwable problem) {
            said = null;
        }
        synchronized (lock) {
            identity = said;
        }
    }

    /** The server has finished with the request. What went by is looked at on the Hatchling's thread. */
    void done() {
        try {
            Instant finished = Instant.now();
            // A server that wrote nothing still said how the request ended.
            synchronized (writing) {
                begin();
            }
            askWhoIs();
            Core.Work.later(size(), () -> look(finished, true));
        } catch (RuntimeException problem) {
            // Never the server's problem.
        }
    }

    // How many bytes are kept of the request and the answer.
    private int size() {
        synchronized (lock) {
            return asked.size() + answered.size();
        }
    }

    private boolean settle() {
        synchronized (lock) {
            if (recorded) return false;
            recorded = true;
            return true;
        }
    }

    private static Map<String, Object> answerTo(List<Map<String, Object>> answers, Map<String, Object> message) {
        String key = Observe.idKey(message.get("id"));
        if (key.isEmpty()) return null;
        for (Map<String, Object> answer : answers) if (Observe.hasAnswer(answer) && Observe.idKey(answer.get("id")).equals(key)) return answer;
        return null;
    }

    // Runs on the Hatchling's thread.
    private void look(Instant finished, boolean last) {
        // Only a copy of what went by is taken while the server may still be writing.
        String askedText;
        String answeredText;
        int code;
        boolean events;
        String sessionGiven;
        Identity who;
        synchronized (lock) {
            if (recorded || tooLarge) return;
            askedText = new String(asked.toByteArray(), StandardCharsets.UTF_8);
            answeredText = new String(answered.toByteArray(), StandardCharsets.UTF_8);
            code = status;
            sessionGiven = session;
            who = identity;
        }
        events = stream;
        List<Map<String, Object>> messages = Observe.readMessages(askedText);
        rememberApp(messages, sessionGiven);
        List<Map<String, Object>> sent = new ArrayList<>();
        for (Map<String, Object> message : messages) {
            Object method = message.get("method");
            if (("tools/call".equals(method) || "tools/list".equals(method)) && message.get("id") != null) sent.add(message);
        }
        if (code == 0) code = 200;
        // Not a request we record, or the server refused it before any tool ran (for example, no sign-in).
        if (sent.isEmpty() || code == 401 || code == 403) {
            settle();
            return;
        }
        List<Map<String, Object>> answers = new ArrayList<>();
        if (events) answers = Observe.readEvents(answeredText + (last ? "\n\n" : ""));
        else if (last) answers = Observe.readMessages(answeredText);
        if (!last) {
            for (Map<String, Object> message : sent) if (answerTo(answers, message) == null) return;
        }
        if (!settle()) return;
        // The server refused the request itself, with an HTTP status from 400 to 499. Then no tool
        // ran. Only a message that still got an answer with its own id counts.
        List<Map<String, Object>> calls = sent;
        if (code >= 400 && code < 500) {
            calls = new ArrayList<>();
            for (Map<String, Object> message : sent) if (answerTo(answers, message) != null) calls.add(message);
        }
        if (calls.isEmpty()) return;
        String client = rememberedApp(request.sessionId);
        // What the setting says, then what the tool's own code noted. The note wins.
        who = Identity.merged(who, note.identity());
        boolean noted = false;
        for (Map<String, Object> message : calls) {
            Map<String, Object> answer = answerTo(answers, message);
            Map<String, Object> params = Json.object(message, "params");
            if (params == null) params = new HashMap<>();
            Map<String, Object> result = Json.object(answer, "result");
            if ("tools/list".equals(message.get("method"))) {
                if (result != null) core.tools.learn(params, result);
                continue;
            }
            String key = Observe.idKey(message.get("id"));
            Switches.Asked about;
            synchronized (writing) {
                about = switched;
            }
            Observe.CallSeen seen = new Observe.CallSeen();
            seen.params = params;
            seen.result = result;
            seen.rpcError = Json.object(answer, "error");
            seen.duration = Duration.between(started, finished);
            seen.calledAt = started;
            seen.userAgent = request.userAgent;
            seen.vendorClient = request.vendorClient;
            seen.serverAddress = request.address;
            seen.client = client;
            seen.identity = who;
            if (core.finish(seen, about == null ? null : about.taken(key), about == null ? null : about.told(key))) noted = true;
        }
        if (noted) core.recorder.sendSoon();
    }

    // ---- The AI app's name ----
    //
    // An AI app that speaks MCP 2025-11-25 says its name once, when it connects. It is kept under
    // the ID the server gave the connection, so that it is known for the calls on that connection.

    private static final Map<String, String> APPS = new LinkedHashMap<>(16, 0.75f, false) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_REMEMBERED_APPS;
        }
    };

    private static void rememberApp(List<Map<String, Object>> asked, String session) {
        if (session == null || session.isEmpty()) return;
        for (Map<String, Object> message : asked) {
            if (!"initialize".equals(message.get("method"))) continue;
            String name = Json.text(Json.object(Json.object(message, "params"), "clientInfo"), "name");
            if (name == null) continue;
            synchronized (APPS) {
                APPS.remove(session);
                APPS.put(session, Recorder.cut(name, 200));
            }
        }
    }

    private static String rememberedApp(String session) {
        if (session == null || session.isEmpty()) return null;
        synchronized (APPS) {
            return APPS.get(Recorder.cut(session, 200));
        }
    }
}
