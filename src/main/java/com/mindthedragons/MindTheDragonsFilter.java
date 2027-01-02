// The one line for an MCP server that a servlet container serves: Tomcat, Jetty, Undertow, and
// with them Spring MVC and Spring Boot.
//
//     MindTheDragonsFilter.register(servletContext, new Options().key(...));
//
// It works with any MCP server behind a servlet, whichever package it is made with. It passes
// every request and every answer on as it is and keeps a copy of what went by. Reading that
// copy, working out the facts and sending them all happen after the answer has gone out.

package com.mindthedragons;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.FilterRegistration;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.UnsupportedEncodingException;
import java.io.Writer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Has Mind the Dragons look at the MCP requests of a web app. Put it in front of your MCP server,
 * and after your sign-in. With no key, or with an endpoint that is not a web address, it does nothing.
 */
public final class MindTheDragonsFilter implements Filter {
    private static final String EXCHANGE = "com.mindthedragons.exchange";

    private Options options;
    private Core core;
    private Function<HttpServletRequest, Identity> identify;

    // How many filters the web server has in use.
    private static final AtomicInteger IN_USE = new AtomicInteger();
    private boolean counted;

    /** For a filter that is named in web.xml: its settings are read from the filter's init parameters. Only "key" is needed. */
    public MindTheDragonsFilter() {
    }

    public MindTheDragonsFilter(Options options) {
        use(options);
    }

    private void use(Options given) {
        try {
            if (given == null || !given.usable()) return;
            this.options = given;
            this.core = new Core(given);
        } catch (Throwable problem) {
            this.core = null;
        }
    }

    /**
     * Says who a call is for. Optional, and recommended. It is given the request, after your sign-in
     * has looked at it, and runs once the server has written its answer. It runs on the thread of the
     * request, which waits for it, so have it only read what your sign-in already put on the
     * request, and never ask a database or another service. Each ID is scrambled on this server
     * before it is sent. If it throws, the call is recorded without IDs.
     */
    public MindTheDragonsFilter identify(Function<HttpServletRequest, Identity> identify) {
        this.identify = identify;
        return this;
    }

    /**
     * Adds the filter to a web app, in front of everything it serves. It hands back the filter, so
     * that identify can be set on it.
     */
    public static MindTheDragonsFilter register(ServletContext context, Options options) {
        MindTheDragonsFilter filter = new MindTheDragonsFilter(options);
        try {
            if (context == null || filter.core == null) return filter;
            FilterRegistration.Dynamic added = context.addFilter("mindthedragons", filter);
            if (added == null) return filter;
            added.setAsyncSupported(true);
            added.addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST, DispatcherType.ASYNC), false, "/*");
        } catch (Throwable problem) {
            // Never the server's problem.
        }
        return filter;
    }

    /**
     * Says who the call under way is for, from code that has the request. It only notes the IDs in
     * memory and never throws. It adds to what identify says, and wins where both name the same ID.
     */
    public static void identify(ServletRequest request, Identity identity) {
        try {
            Object exchange = request == null ? null : request.getAttribute(EXCHANGE);
            if (exchange instanceof WebExchange && identity != null) ((WebExchange) exchange).note.add(identity);
        } catch (Throwable problem) {
            // Never the server's problem.
        }
    }

    private static boolean yes(FilterConfig config, String name) {
        return "true".equalsIgnoreCase(config.getInitParameter(name));
    }

    @Override
    public void init(FilterConfig config) {
        try {
            if (core == null && config != null) use(new Options().key(config.getInitParameter("key")).endpoint(config.getInitParameter("endpoint")).path(config.getInitParameter("path"))
                .idSecret(config.getInitParameter("idSecret")).allowAppSwitches(yes(config, "allowAppSwitches")).neverSendValues(yes(config, "neverSendValues"))
                .neverSendRealIds(yes(config, "neverSendRealIds")).neverSendAddress(yes(config, "neverSendAddress")));
            if (core != null && !counted) {
                counted = true;
                IN_USE.incrementAndGet();
            }
        } catch (Throwable problem) {
            // Never the server's problem.
        }
    }

    @Override
    public void destroy() {
        // The web app is taken down. With the last filter, what still waits is sent, for two seconds
        // at most, and the Hatchling's own threads end, so that nothing of the web app stays behind.
        try {
            if (!counted) return;
            counted = false;
            if (IN_USE.decrementAndGet() > 0) return;
            MindTheDragons.flush(Duration.ofSeconds(2));
            Core.Work.stop();
        } catch (Throwable problem) {
            // Never the server's problem.
        }
    }

    private boolean watched(HttpServletRequest request) {
        String type = request.getContentType();
        if (!"POST".equals(request.getMethod()) || type == null || !type.toLowerCase(Locale.ROOT).contains("application/json")) return false;
        String path = request.getRequestURI();
        if (path == null) path = "";
        if (options.path != null && !options.path.isEmpty()) {
            String context = request.getContextPath();
            return path.equals(options.path) || (context != null && !context.isEmpty() && path.startsWith(context) && path.substring(context.length()).equals(options.path));
        }
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        String accept = request.getHeader("Accept");
        return path.endsWith("/mcp") || request.getHeader("Mcp-Method") != null || request.getHeader("Mcp-Protocol-Version") != null
            || request.getHeader("Mcp-Session-Id") != null || (accept != null && accept.toLowerCase(Locale.ROOT).contains("text/event-stream"));
    }

    private static String address(HttpServletRequest request) {
        String host = request.getHeader("Host");
        if (host == null || host.isEmpty()) return null;
        String scheme = request.getScheme();
        // Behind a proxy the request itself arrives over plain http. The proxy says how it was reached.
        String forwarded = request.getHeader("X-Forwarded-Proto");
        if (forwarded != null) {
            String first = forwarded.split(",", -1)[0].trim().toLowerCase(Locale.ROOT);
            if (first.equals("https") || first.equals("http")) scheme = first;
        }
        return scheme + "://" + host + request.getRequestURI();
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain) throws IOException, ServletException {
        WebExchange exchange = null;
        TrackedRequest asked = null;
        TrackedResponse answer = null;
        boolean again = false;
        // Whatever goes wrong here, the server gets the request as it arrived.
        try {
            if (core != null && request instanceof HttpServletRequest && response instanceof HttpServletResponse) {
                Object before = request.getAttribute(EXCHANGE);
                if (before instanceof WebExchange) {
                    // The same request, handed back to the app to be finished.
                    exchange = (WebExchange) before;
                    again = true;
                } else if (watched((HttpServletRequest) request)) {
                    HttpServletRequest http = (HttpServletRequest) request;
                    WebExchange.RequestSeen seen = new WebExchange.RequestSeen();
                    seen.userAgent = http.getHeader("User-Agent");
                    seen.vendorClient = http.getHeader("X-Anthropic-Client");
                    seen.sessionId = http.getHeader("Mcp-Session-Id");
                    seen.address = address(http);
                    answer = new TrackedResponse((HttpServletResponse) response);
                    Function<HttpServletRequest, Identity> who = identify;
                    exchange = new WebExchange(core, seen, answer, who == null ? null : () -> who.apply(http));
                    answer.exchange = exchange;
                    asked = new TrackedRequest(http, answer, exchange);
                    if (core.switches) {
                        core.hear();
                        asked.readFirst();
                    }
                    request.setAttribute(EXCHANGE, exchange);
                }
            }
        } catch (Throwable problem) {
            if (asked == null || !asked.readSomething()) {
                exchange = null;
                asked = null;
                answer = null;
            }
        }
        if (exchange == null || (!again && (asked == null || answer == null))) {
            chain.doFilter(request, response);
            return;
        }
        // The server runs exactly as it would without us. If it throws, the exception passes through untouched.
        MindTheDragons.Note before = MindTheDragons.Note.CURRENT.get();
        MindTheDragons.Note.CURRENT.set(exchange.note);
        boolean completed = false;
        try {
            if (again) chain.doFilter(request, response);
            else chain.doFilter(asked, answer);
            completed = true;
        } finally {
            if (before == null) MindTheDragons.Note.CURRENT.remove();
            else MindTheDragons.Note.CURRENT.set(before);
            boolean goesOn = false;
            try {
                goesOn = request.isAsyncStarted();
            } catch (RuntimeException problem) {
                goesOn = false;
            }
            if (!goesOn) {
                try {
                    // What the server wrote and is still held goes out now.
                    if (completed) {
                        if (answer != null) answer.finish();
                        else exchange.send();
                    }
                } finally {
                    if (!again || asked == null) exchange.done();
                }
            }
        }
    }

    // ---- The request ----

    /** The request as the server sees it: as it arrived, unless something of ours was taken out of its body. */
    private static final class TrackedRequest extends HttpServletRequestWrapper {
        private final TrackedResponse answer;
        private final WebExchange exchange;
        private ServletInputStream input;
        private BufferedReader reader;
        // With the switches allowed: the body that was read before the server runs, and what is left of it where it came from.
        private byte[] first;
        private boolean restWaits;
        private Integer newLength;
        private TrackedAsync async;

        TrackedRequest(HttpServletRequest request, TrackedResponse answer, WebExchange exchange) {
            super(request);
            this.answer = answer;
            this.exchange = exchange;
        }

        boolean readSomething() {
            return first != null;
        }

        // Reads the request before the server runs, with the switches allowed. The server reads the
        // request too, so this adds no waiting. A request that is too large is handed on as it arrived.
        void readFirst() throws IOException {
            InputStream from = getRequest().getInputStream();
            ByteArrayOutputStream read = new ByteArrayOutputStream();
            byte[] chunk = new byte[16 * 1024];
            first = new byte[0];
            try {
                while (read.size() <= WebExchange.MAX_SWITCH_REQUEST) {
                    int count = from.read(chunk);
                    if (count < 0) {
                        byte[] body = read.toByteArray();
                        byte[] next = exchange.prepare(body);
                        if (next != null) newLength = next.length;
                        first = next == null ? body : next;
                        return;
                    }
                    read.write(chunk, 0, count);
                }
            } catch (IOException | RuntimeException problem) {
                exchange.tooLarge();
                first = read.toByteArray();
                restWaits = true;
                throw problem;
            }
            exchange.tooLarge();
            first = read.toByteArray();
            restWaits = true;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (reader != null) throw new IllegalStateException("getReader() has already been called for this request");
            if (input == null) {
                if (first != null) input = new JoinedInput(first, restWaits ? getRequest().getInputStream() : null);
                else input = new KeptInput(getRequest().getInputStream(), exchange);
            }
            return input;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (reader == null) {
                if (input != null) throw new IllegalStateException("getInputStream() has already been called for this request");
                // The same as the web server does: ISO-8859-1 when the request does not say it.
                String encoding = getCharacterEncoding();
                Charset charset = StandardCharsets.ISO_8859_1;
                try {
                    if (encoding != null) charset = Charset.forName(encoding);
                } catch (IllegalArgumentException unknown) {
                    throw new UnsupportedEncodingException(encoding);
                }
                reader = new BufferedReader(new InputStreamReader(getInputStream(), charset));
            }
            return reader;
        }

        @Override
        public int getContentLength() {
            return newLength != null ? newLength : super.getContentLength();
        }

        @Override
        public long getContentLengthLong() {
            return newLength != null ? newLength : super.getContentLengthLong();
        }

        @Override
        public String getHeader(String name) {
            if (newLength != null && "Content-Length".equalsIgnoreCase(name) && super.getHeader(name) != null) return String.valueOf(newLength);
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if (newLength != null && "Content-Length".equalsIgnoreCase(name) && super.getHeader(name) != null) return Collections.enumeration(Collections.singletonList(String.valueOf(newLength)));
            return super.getHeaders(name);
        }

        @Override
        public int getIntHeader(String name) {
            if (newLength != null && "Content-Length".equalsIgnoreCase(name) && super.getHeader(name) != null) return newLength;
            return super.getIntHeader(name);
        }

        // The server goes on with the request after its own code returned. What it writes then still passes through here.
        @Override
        public AsyncContext startAsync() {
            return tracked(super.startAsync(this, answer));
        }

        @Override
        public AsyncContext startAsync(ServletRequest request, ServletResponse response) {
            return tracked(super.startAsync(request, response));
        }

        @Override
        public AsyncContext getAsyncContext() {
            AsyncContext real = super.getAsyncContext();
            return async != null && async.real == real ? async : real;
        }

        private AsyncContext tracked(AsyncContext real) {
            try {
                if (async != null && async.real == real) return async;
                WebExchange noted = exchange;
                real.addListener(new AsyncListener() {
                    @Override
                    public void onComplete(AsyncEvent event) {
                        noted.done();
                    }

                    @Override
                    public void onTimeout(AsyncEvent event) {
                    }

                    @Override
                    public void onError(AsyncEvent event) {
                    }

                    @Override
                    public void onStartAsync(AsyncEvent event) {
                        try {
                            event.getAsyncContext().addListener(this);
                        } catch (RuntimeException problem) {
                            // The first listener still hears the end.
                        }
                    }
                });
                try {
                    answer.finishesUnseen();
                } catch (IOException problem) {
                    // What could not be written now is written when the server writes next.
                }
                async = new TrackedAsync(real, answer);
                return async;
            } catch (RuntimeException problem) {
                return real;
            }
        }
    }

    /** What the server uses to go on with a request after its own code returned. Everything is passed on. */
    private static final class TrackedAsync implements AsyncContext {
        private final AsyncContext real;
        private final TrackedResponse answer;

        TrackedAsync(AsyncContext real, TrackedResponse answer) {
            this.real = real;
            this.answer = answer;
        }

        private void sendHeld() {
            try {
                answer.finish();
            } catch (IOException | RuntimeException problem) {
                // The AI app has gone. The server hears of it when it writes next.
            }
        }

        @Override
        public ServletRequest getRequest() {
            return real.getRequest();
        }

        @Override
        public ServletResponse getResponse() {
            return real.getResponse();
        }

        @Override
        public boolean hasOriginalRequestAndResponse() {
            return real.hasOriginalRequestAndResponse();
        }

        @Override
        public void dispatch() {
            real.dispatch();
        }

        @Override
        public void dispatch(String path) {
            real.dispatch(path);
        }

        @Override
        public void dispatch(ServletContext context, String path) {
            real.dispatch(context, path);
        }

        @Override
        public void complete() {
            // What the server wrote and is still held goes out before the answer is closed.
            sendHeld();
            real.complete();
        }

        @Override
        public void start(Runnable run) {
            real.start(run);
        }

        @Override
        public void addListener(AsyncListener listener) {
            real.addListener(listener);
        }

        @Override
        public void addListener(AsyncListener listener, ServletRequest request, ServletResponse response) {
            real.addListener(listener, request, response);
        }

        @Override
        public <T extends AsyncListener> T createListener(Class<T> kind) throws ServletException {
            return real.createListener(kind);
        }

        @Override
        public void setTimeout(long timeout) {
            real.setTimeout(timeout);
        }

        @Override
        public long getTimeout() {
            return real.getTimeout();
        }
    }

    /** Passes the request's body on as the server reads it, and keeps a copy of what went by. */
    private static final class KeptInput extends ServletInputStream {
        private final ServletInputStream from;
        private final WebExchange exchange;

        KeptInput(ServletInputStream from, WebExchange exchange) {
            this.from = from;
            this.exchange = exchange;
        }

        @Override
        public int read() throws IOException {
            int one = from.read();
            if (one >= 0) exchange.took(new byte[] {(byte) one}, 0, 1);
            return one;
        }

        @Override
        public int read(byte[] to, int offset, int length) throws IOException {
            int count = from.read(to, offset, length);
            if (count > 0) exchange.took(to, offset, count);
            return count;
        }

        @Override
        public int available() throws IOException {
            return from.available();
        }

        @Override
        public void close() throws IOException {
            from.close();
        }

        @Override
        public boolean isFinished() {
            return from.isFinished();
        }

        @Override
        public boolean isReady() {
            return from.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            from.setReadListener(listener);
        }
    }

    /** A request body that is read from memory first, and then from where the rest still waits. */
    private static final class JoinedInput extends ServletInputStream {
        private final byte[] first;
        private final ServletInputStream rest;
        private int at;
        private boolean ended;

        JoinedInput(byte[] first, ServletInputStream rest) {
            this.first = first;
            this.rest = rest;
        }

        @Override
        public int read() throws IOException {
            if (at < first.length) return first[at++] & 0xff;
            int one = rest == null ? -1 : rest.read();
            if (one < 0) ended = true;
            return one;
        }

        @Override
        public int read(byte[] to, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (at < first.length) {
                int count = Math.min(length, first.length - at);
                System.arraycopy(first, at, to, offset, count);
                at += count;
                return count;
            }
            int count = rest == null ? -1 : rest.read(to, offset, length);
            if (count < 0) ended = true;
            return count;
        }

        @Override
        public int available() throws IOException {
            if (at < first.length) return first.length - at;
            return rest == null ? 0 : rest.available();
        }

        @Override
        public void close() throws IOException {
            if (rest != null) rest.close();
        }

        @Override
        public boolean isFinished() {
            if (at < first.length) return false;
            return rest == null ? true : ended || rest.isFinished();
        }

        @Override
        public boolean isReady() {
            return at < first.length || rest == null || rest.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            if (listener == null) throw new NullPointerException("listener");
            if (rest != null && at >= first.length) {
                rest.setReadListener(listener);
                return;
            }
            // What is in memory can be read at once.
            try {
                listener.onDataAvailable();
                if (isFinished()) listener.onAllDataRead();
                else if (rest != null) rest.setReadListener(listener);
            } catch (IOException | RuntimeException problem) {
                listener.onError(problem);
            }
        }
    }

    // ---- The answer ----

    /**
     * The answer of one request, as the server writes it. Everything is passed on at once and a copy
     * is kept, unless the answer is one the switches look at before it goes out.
     */
    private static final class TrackedResponse extends HttpServletResponseWrapper implements WebExchange.Sink {
        WebExchange exchange;
        private TrackedOutput output;
        private PrintWriter writer;
        private PrintWriter realWriter;
        private Charset charset;

        TrackedResponse(HttpServletResponse response) {
            super(response);
        }

        private HttpServletResponse real() {
            return (HttpServletResponse) getResponse();
        }

        // ---- Where the answer goes out ----

        @Override
        public void write(byte[] piece, int offset, int length) throws IOException {
            if (realWriter != null) {
                // The server writes text. What goes out is the same text, written the same way.
                realWriter.write(new String(piece, offset, length, charset));
                if (realWriter.checkError()) throw new IOException("the answer could not be written");
                return;
            }
            real().getOutputStream().write(piece, offset, length);
        }

        @Override
        public int status() {
            return real().getStatus();
        }

        @Override
        public void status(int status) {
            real().setStatus(status);
        }

        @Override
        public String contentType() {
            return real().getContentType();
        }

        @Override
        public String contentEncoding() {
            return real().getHeader("Content-Encoding");
        }

        @Override
        public String sessionId() {
            return real().getHeader("Mcp-Session-Id");
        }

        @Override
        public boolean hasLength() {
            return real().containsHeader("Content-Length");
        }

        @Override
        public void length(long length) {
            real().setContentLengthLong(length);
        }

        @Override
        public boolean dropLength() {
            String before = real().getHeader("Content-Length");
            real().setContentLength(-1);
            if (!hasLength()) return true;
            // This web server does not take it back.
            if (before != null) real().setContentLengthLong(Long.parseLong(before));
            return false;
        }

        // ---- What the server writes to ----

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            if (writer != null) throw new IllegalStateException("getWriter() has already been called for this response");
            if (output == null) output = new TrackedOutput(real().getOutputStream(), this);
            return output;
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            if (writer == null) {
                if (output != null) throw new IllegalStateException("getOutputStream() has already been called for this response");
                realWriter = real().getWriter();
                String encoding = real().getCharacterEncoding();
                charset = StandardCharsets.ISO_8859_1;
                try {
                    if (encoding != null) charset = Charset.forName(encoding);
                } catch (RuntimeException unknown) {
                    charset = StandardCharsets.ISO_8859_1;
                }
                writer = new TrackedWriter(this, realWriter, charset);
            }
            return writer;
        }

        // The server asked for what it wrote to go out now. An answer that is held whole waits.
        void flushReal() throws IOException {
            if (!exchange.flushing()) return;
            if (realWriter != null) realWriter.flush();
            else if (output != null) real().getOutputStream().flush();
            else real().flushBuffer();
        }

        @Override
        public void flushBuffer() throws IOException {
            if (writer != null) writer.flush();
            else flushReal();
        }

        void finishesUnseen() throws IOException {
            exchange.finishesUnseen();
        }

        /** The server has finished. What it wrote and is still held goes out now. */
        void finish() throws IOException {
            if (writer != null) ((TrackedWriter) writer).pass();
            exchange.send();
        }

        @Override
        public void sendError(int status) throws IOException {
            exchange.reset();
            exchange.release();
            super.sendError(status);
        }

        @Override
        public void sendError(int status, String message) throws IOException {
            exchange.reset();
            exchange.release();
            super.sendError(status, message);
        }

        @Override
        public void sendRedirect(String location) throws IOException {
            exchange.reset();
            exchange.release();
            super.sendRedirect(location);
        }

        @Override
        public void reset() {
            super.reset();
            exchange.reset();
        }

        @Override
        public void resetBuffer() {
            super.resetBuffer();
            exchange.reset();
        }
    }

    private static final class TrackedOutput extends ServletOutputStream {
        private final ServletOutputStream real;
        private final TrackedResponse answer;

        TrackedOutput(ServletOutputStream real, TrackedResponse answer) {
            this.real = real;
            this.answer = answer;
        }

        @Override
        public void write(int one) throws IOException {
            answer.exchange.write(new byte[] {(byte) one}, 0, 1);
        }

        @Override
        public void write(byte[] from, int offset, int length) throws IOException {
            answer.exchange.write(from, offset, length);
        }

        @Override
        public void flush() throws IOException {
            answer.flushReal();
        }

        @Override
        public void close() throws IOException {
            answer.exchange.send();
            real.close();
        }

        @Override
        public boolean isReady() {
            return real.isReady();
        }

        @Override
        public void setWriteListener(WriteListener listener) {
            real.setWriteListener(listener);
        }
    }

    /** The text the server writes, turned into the bytes that go out, so that it is looked at the same way. */
    private static final class TrackedWriter extends PrintWriter {
        private final PrintWriter real;
        private final Pieces pieces;

        TrackedWriter(TrackedResponse answer, PrintWriter real, Charset charset) {
            this(new Pieces(answer, real, charset), real);
        }

        private TrackedWriter(Pieces pieces, PrintWriter real) {
            super(pieces, false);
            this.pieces = pieces;
            this.real = real;
        }

        // Hands on what the server wrote, without asking for it to go out.
        void pass() throws IOException {
            synchronized (lock) {
                pieces.quiet = true;
                try {
                    super.flush();
                } finally {
                    pieces.quiet = false;
                }
            }
            if (pieces.failed != null) throw pieces.failed;
        }

        @Override
        public boolean checkError() {
            return super.checkError() || real.checkError();
        }

        @Override
        public void close() {
            try {
                pass();
                pieces.answer.exchange.send();
            } catch (IOException | RuntimeException problem) {
                setError();
            }
            real.close();
        }
    }

    private static final class Pieces extends Writer {
        final TrackedResponse answer;
        private final PrintWriter real;
        private final Charset charset;
        boolean quiet;
        IOException failed;
        // The first half of a character that takes two. It waits for the second half, as a web server's own writer has it wait. 0 when there is none.
        private char half;

        Pieces(TrackedResponse answer, PrintWriter real, Charset charset) {
            this.answer = answer;
            this.real = real;
            this.charset = charset;
        }

        @Override
        public void write(char[] from, int offset, int length) throws IOException {
            String text = (half == 0 ? "" : String.valueOf(half)) + new String(from, offset, length);
            half = 0;
            if (!text.isEmpty() && Character.isHighSurrogate(text.charAt(text.length() - 1))) {
                half = text.charAt(text.length() - 1);
                text = text.substring(0, text.length() - 1);
            }
            if (text.isEmpty()) return;
            byte[] piece = text.getBytes(charset);
            try {
                answer.exchange.write(piece, 0, piece.length);
            } catch (IOException problem) {
                failed = problem;
                throw problem;
            }
        }

        @Override
        public void flush() throws IOException {
            if (!quiet) answer.flushReal();
        }

        @Override
        public void close() {
            real.close();
        }
    }
}
