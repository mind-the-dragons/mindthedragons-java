// The Mind the Dragons Hatchling for Java. It shows the owner of an MCP server how AI apps use
// its tools.
//
// Rules this package keeps:
//   - It adds no waiting to the server's answer. While a call is under way it only keeps a copy
//     of what goes by. Everything else happens afterwards, on a thread of its own: reading the
//     request and the answer, working out the facts, and sending them.
//   - It never changes the request, the answer, or an exception of the server. The one exception
//     is what the switches in the Mind the Dragons app add, which the customer's own code has to
//     allow first with allowAppSwitches (see Switches.java). Without it, nothing in this package
//     touches a request or an answer.
//   - It reads inputs and outputs only in memory, on the customer's server, to work out facts:
//     which tool, whether the call was rejected, and which input was not valid. Only those facts
//     are sent. By default no value is sent. What a tool sends back is never sent.
//   - Who a call is for is optional. The customer's code says it. Each ID is scrambled on the
//     customer's server before it is sent.
//   - A problem in this package must never reach the customer's server. Every step is guarded.

package com.mindthedragons;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** The Mind the Dragons Hatchling. */
public final class MindTheDragons {
    private MindTheDragons() {
    }

    /** The version of this Hatchling. Raise it with every change to the code. */
    public static final String VERSION = "0.2.1";

    /** A server's input and output, as {@link #trackStdio(InputStream, OutputStream, Options)} hands them back. */
    public static final class Streams {
        private final InputStream input;
        private final OutputStream output;

        Streams(InputStream input, OutputStream output) {
            this.input = input;
            this.output = output;
        }

        /** What the server reads its messages from. */
        public InputStream input() {
            return input;
        }

        /** What the server writes its answers to. */
        public OutputStream output() {
            return output;
        }
    }

    /**
     * Wraps the stream a server gets its messages from and the stream it answers on, for a server
     * that is not reached over the web, such as one over standard input and output. It hands back a
     * pair that behaves exactly like them: give the pair to your MCP package in their place.
     * With no key, or with an endpoint that is not a web address, it hands back what it was given.
     */
    public static Streams trackStdio(InputStream input, OutputStream output, Options options) {
        try {
            if (input == null || output == null || options == null || !options.usable()) return new Streams(input, output);
            Stdio.Session session = new Stdio.Session(new Core(options));
            return new Streams(new Stdio.Input(session, input), new Stdio.Output(session, output));
        } catch (Throwable problem) {
            return new Streams(input, output);
        }
    }

    /**
     * The same for a server that reads System.in and writes System.out itself: both are replaced.
     * Call it before your MCP package starts. With no key, or with an endpoint that is not a web
     * address, it changes nothing.
     */
    public static void trackStdio(Options options) {
        try {
            if (options == null || !options.usable()) return;
            PrintStream before = System.out;
            Streams streams = trackStdio(System.in, before, options);
            System.setIn(streams.input());
            System.setOut(new PrintStream(streams.output(), true, charsetOf(before)));
        } catch (Throwable problem) {
            // Never the server's problem.
        }
    }

    // How a stream writes letters. Java 18 and later say it.
    private static Charset charsetOf(PrintStream stream) {
        try {
            return (Charset) PrintStream.class.getMethod("charset").invoke(stream);
        } catch (ReflectiveOperationException | RuntimeException older) {
            // Java 17: the setting Java itself reads for System.out.
        }
        try {
            String named = System.getProperty("sun.stdout.encoding");
            if (named != null) return Charset.forName(named);
        } catch (RuntimeException unknown) {
            // The computer's own way is used.
        }
        return Charset.defaultCharset();
    }

    /**
     * Makes a recorder for a server the one line does not cover. Your own code tells it about each
     * tool call with record. What it records is sent in the background.
     */
    public static Recorder createRecorder(RecorderOptions options) {
        Recorder recorder = new Recorder(options, true);
        Core.Work.flushAtExit();
        return recorder;
    }

    /**
     * Says who the call under way is for, from inside a tool. It only notes the IDs in memory. It
     * adds no waiting and never throws. It adds to what the identify setting says, and wins where
     * both name the same ID. It works on a server that is reached over the web, where your MCP
     * package runs a tool on the thread of its request. Where it does not, it does nothing.
     */
    public static void identify(Identity identity) {
        try {
            Note noted = Note.CURRENT.get();
            if (noted != null && identity != null) noted.add(identity);
        } catch (Throwable problem) {
            // Never the server's problem.
        }
    }

    /**
     * Sends what every recorder and every tracked server has noted, and waits until that is done
     * or the time is up. A server does not need it. Use it where the platform stops all work once
     * an answer is out, or before the program ends.
     */
    public static void flush(Duration within) {
        try {
            Duration most = within == null ? Duration.ofSeconds(10) : within;
            CountDownLatch done = new CountDownLatch(1);
            Thread thread = new Thread(() -> {
                try {
                    Core.Work.drain(most);
                    for (Recorder recorder : Recorder.everyone()) recorder.flush();
                } finally {
                    done.countDown();
                }
            }, "mindthedragons-flush");
            thread.setDaemon(true);
            thread.start();
            done.await(most.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Throwable problem) {
            // Never the server's problem.
        }
    }

    /** What a server's own code noted with identify for the request that is under way. */
    static final class Note {
        static final ThreadLocal<Note> CURRENT = new ThreadLocal<>();

        private Identity identity;

        synchronized void add(Identity more) {
            identity = Identity.merged(identity, more);
        }

        synchronized Identity identity() {
            return identity;
        }
    }
}
