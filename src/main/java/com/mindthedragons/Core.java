// What the one line needs for one server, however that server is reached, and the Hatchling's
// own thread.

package com.mindthedragons;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

final class Core {
    // The customer's identify may take this long. After that the call is recorded without IDs.
    private static final Duration IDENTIFY_WITHIN = Duration.ofSeconds(2);

    private static final Map<String, Recorder> TRACKED = new HashMap<>();

    // The folder the switches are remembered in. Tests put it elsewhere.
    static Supplier<Path> memoryFolderFor = Recorder::memoryFolder;
    // For tests: the clock of the recorders that the one line makes.
    static Supplier<java.time.Instant> clock;

    // For tests: a server that starts again knows nothing of the one before.
    static void startOver() {
        synchronized (TRACKED) {
            TRACKED.clear();
        }
    }

    final Options options;
    final Recorder recorder;
    final Observe.KnownTools tools;
    // Whether the customer's code allows the switches that change what agents see.
    final boolean switches;

    Core(Options options) {
        this.options = options;
        this.recorder = recorderFor(options);
        this.switches = options.allowAppSwitches && !options.neverSendValues;
        List<Map<String, Object>> given = options.tools;
        if (switches && given != null) given = Switches.ownTools(given);
        this.tools = new Observe.KnownTools(recorder, given);
        // What an earlier start of this server knew about the switches is read at once.
        if (switches) recorder.useMemory(memoryFolderFor.get());
        // A server that allows the switches asks at once what is turned on, on the Hatchling's
        // thread, so that it knows before an AI app asks for the list of tools.
        hear();
        Work.flushAtExit();
    }

    private static Recorder recorderFor(Options options) {
        String endpoint = Recorder.cleanEndpoint(options.endpoint);
        synchronized (TRACKED) {
            String id = endpoint + "\n" + options.key;
            Recorder known = TRACKED.get(id);
            if (known != null) {
                known.restrict(options.neverSendValues, options.neverSendRealIds, options.neverSendAddress);
                return known;
            }
            RecorderOptions settings = new RecorderOptions().key(options.key).endpoint(options.endpoint).idSecret(options.idSecret)
                .neverSendValues(options.neverSendValues).neverSendRealIds(options.neverSendRealIds).neverSendAddress(options.neverSendAddress)
                .timeout(options.timeout).httpClient(options.httpClient);
            settings.now = clock;
            Recorder recorder = new Recorder(settings, false);
            TRACKED.put(id, recorder);
            return recorder;
        }
    }

    /**
     * Has the ingest service asked, on the Hatchling's thread, what is turned on in the app. The
     * recorder asks only when it has not heard or asked for a while. Nothing waits for it.
     */
    void hear() {
        try {
            if (switches && recorder.refreshIsDue()) Work.later(0, recorder::refresh);
        } catch (RuntimeException problem) {
            // Never the server's problem.
        }
    }

    /** Records one call or one report, on the Hatchling's thread. It says whether anything was noted. */
    boolean finish(Observe.CallSeen seen, Map<String, Object> taken, Switches.Report told) {
        if (told != null) {
            // The agent got the answer of an added tool. What it reported says who sent it, the way a call does.
            Recorder.Facts facts = new Recorder.Facts();
            facts.time = seen.calledAt;
            facts.userAgent = seen.userAgent;
            facts.identity = seen.identity;
            facts.vendorClient = seen.vendorClient;
            facts.switches = true;
            Observe.sentBy(facts, seen.params, seen.client);
            facts.modelText = Observe.modelSaid(seen.params, taken == null ? null : taken.get("model"));
            recorder.report(told.text, told.kind, facts);
            return true;
        }
        seen.switches = switches;
        seen.taken = taken;
        return Observe.recordCall(recorder, tools, options, seen);
    }

    /**
     * Asks the customer's identify who a call is for, on a thread of its own. It runs after the
     * answer has gone out. A setting that throws, or takes too long, says nothing.
     */
    static Identity whoIs(Supplier<Identity> identify) {
        if (identify == null) return null;
        try {
            Identity[] said = new Identity[1];
            CountDownLatch done = new CountDownLatch(1);
            Thread thread = new Thread(() -> {
                try {
                    said[0] = identify.get();
                } catch (Throwable problem) {
                    said[0] = null;
                } finally {
                    done.countDown();
                }
            }, "mindthedragons-identify");
            thread.setDaemon(true);
            thread.start();
            return done.await(IDENTIFY_WITHIN.toMillis(), TimeUnit.MILLISECONDS) ? said[0] : null;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable problem) {
            return null;
        }
    }

    /** The Hatchling's own thread. One piece of work runs after the other, away from the server's own work. */
    static final class Work {
        private Work() {
        }

        // At most this many pieces of work wait, and they keep at most this many bytes of requests
        // and answers. Past that, new ones are dropped.
        private static final int MAX_WAITING = 2000;
        static final long MAX_WAITING_BYTES = 32L * 1024 * 1024;

        private static final class Job {
            final int size;
            final Runnable run;

            Job(int size, Runnable run) {
                this.size = size;
                this.run = run;
            }
        }

        private static final BlockingQueue<Job> WAITING = new ArrayBlockingQueue<>(MAX_WAITING);
        private static final AtomicLong WAITING_BYTES = new AtomicLong();
        private static volatile Thread worker;
        private static Thread atExit;

        private static void start() {
            if (worker != null) return;
            synchronized (Work.class) {
                if (worker != null) return;
                Thread thread = new Thread(() -> {
                    while (Thread.currentThread() == worker) {
                        try {
                            Job job = WAITING.take();
                            try {
                                job.run.run();
                            } finally {
                                WAITING_BYTES.addAndGet(-job.size);
                            }
                        } catch (InterruptedException stopped) {
                            // The loop says whether there is more to do.
                        } catch (Throwable problem) {
                            // A problem in our code must never reach the customer's server.
                        }
                    }
                }, "mindthedragons");
                thread.setDaemon(true);
                worker = thread;
                thread.start();
            }
            flushAtExit();
        }

        /**
         * Hands a piece of work over, with the number of bytes it keeps. Fast, and never blocks: when
         * too much waits, the work is dropped. It says whether the work was taken.
         */
        static boolean later(int size, Runnable job) {
            try {
                start();
                if (WAITING_BYTES.addAndGet(size) <= MAX_WAITING_BYTES && WAITING.offer(new Job(size, job))) return true;
                WAITING_BYTES.addAndGet(-size);
            } catch (Throwable problem) {
                // Never the server's problem.
            }
            return false;
        }

        /** Ends the Hatchling's own threads, for a web app that is taken down. They start again when there is work. */
        static void stop() {
            synchronized (Work.class) {
                Thread running = worker;
                worker = null;
                if (running != null) running.interrupt();
                try {
                    if (atExit != null) Runtime.getRuntime().removeShutdownHook(atExit);
                } catch (IllegalStateException ending) {
                    // The program is ending already.
                }
                atExit = null;
            }
            for (Recorder recorder : Recorder.everyone()) recorder.stop();
        }

        /** Waits until the work that waits now is done, or the time is up. */
        static void drain(Duration within) {
            try {
                CountDownLatch done = new CountDownLatch(1);
                long until = System.nanoTime() + within.toNanos();
                start();
                if (!WAITING.offer(new Job(0, done::countDown), within.toNanos(), TimeUnit.NANOSECONDS)) return;
                done.await(until - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }

        /**
         * When the program ends, what is still noted is sent, for two seconds at most. A server that
         * is started for each chat would otherwise lose its last calls.
         */
        static void flushAtExit() {
            try {
                synchronized (Work.class) {
                    if (atExit != null) return;
                    atExit = new Thread(() -> MindTheDragons.flush(Duration.ofSeconds(2)), "mindthedragons-exit");
                    Runtime.getRuntime().addShutdownHook(atExit);
                }
            } catch (Throwable problem) {
                // Never the server's problem.
            }
        }
    }
}
