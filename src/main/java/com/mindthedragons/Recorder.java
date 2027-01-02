// The Mind the Dragons Hatchling for Java: the recorder.
//
// It keeps the facts of finished tool calls in a list in memory and sends them afterwards, on a
// thread of its own. Rules this file must keep:
//   - It never slows or breaks a tool call. record only adds to a list in memory. Sending happens
//     on another thread and gives up after a short time. Neither one ever throws.
//   - By default it sends no value an agent sent, and it never sends what a tool sent back. There
//     is one exception, and it is off until the customer turns it on in the Mind the Dragons app,
//     for one tool and one input: the value of that input is then sent, either on every call or
//     only when a call was rejected because of it. The ingest service says what is turned on in
//     its answer to each batch. Such a value goes through safeValue first, which leaves out
//     secrets. With neverSendValues the customer's own code rules it out, whatever the app says.
//   - The name of an input is sent only when that name is in the tool's own definition.
//   - An ID the customer's code gives for a call (its user, its account, or an ID of the
//     customer's own naming) is scrambled here, with a secret that is on this server, before it is
//     sent. The ID itself is sent only for an ID the customer turned on in the Mind the Dragons
//     app, only when it is a plain ID, and never when it is an email address. neverSendRealIds
//     rules it out.
//   - It has no dependencies. It uses only Java's standard library.

package com.mindthedragons;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Keeps the facts of tool calls in memory and sends them to Mind the Dragons. Make one with
 * {@link MindTheDragons#createRecorder}. {@link #record} never throws and never waits on the network.
 */
public final class Recorder {
    // Which Hatchling this is. It is sent with every request to the ingest service, in the header
    // "X-MTD-SDK", so that Mind the Dragons can see which servers run an old version. It says
    // nothing about the customer's server.
    static final String SDK_NAME = "hatchling-java";

    static final Set<String> OUTCOMES = Set.of(Outcome.SUCCESS, Outcome.PENDING, Outcome.INPUT_REQUIRED, Outcome.INVALID_ARGUMENTS, Outcome.ERROR, Outcome.TIMEOUT, Outcome.CANCELLED, Outcome.UNKNOWN);
    private static final Set<String> FAILURE_KINDS = Set.of("validation", "permission", "timeout", "rate_limited", "upstream_4xx", "upstream_5xx", "cancelled", "internal");
    // Why an input was not valid. A fixed list. Anything else is sent as "other".
    private static final Set<String> INVALID_REASONS = Set.of("missing", "wrong_type", "not_allowed_value", "wrong_format", "out_of_range", "other");
    // The fields of a call's "_meta" in which AI apps send the ID of the chat a call belongs to.
    static final List<String> CHAT_SOURCES = List.of("openai/session", "com.anthropic/session", "vscode.conversationId", "gen_ai.conversation.id", "sessionId");
    // The name a chat's ID is scrambled under. It is not a name an ID of the customer's can have.
    private static final String CHAT_NAME = "(chat)";

    private static final int FORMAT_VERSION = 1;
    private static final int MAX_QUEUE = 1000;
    private static final int MAX_BATCH = 200;
    private static final Duration PAUSE_ASK_EVERY = Duration.ofHours(1);
    private static final Duration MAX_PAUSE = Duration.ofDays(32);
    private static final int MAX_INVALID_INPUTS = 20;
    private static final int MAX_VALUES = 20;
    private static final Duration SETTINGS_FRESH = Duration.ofMinutes(1);
    private static final Duration REMEMBERED = Duration.ofDays(30);
    private static final Duration ASK_BEFORE_SENDING = Duration.ofSeconds(3);
    private static final Duration ASK_EVERY = Duration.ofSeconds(30);
    private static final int MAX_REQUEST_CHARACTERS = 200_000;
    private static final int MAX_ANSWER_BYTES = 64 * 1024;
    private static final int MAX_OWN_IDS = 3;
    private static final int MAX_ID_LENGTH = 512;
    private static final int MAX_NAMES = 50;
    private static final Duration NAMES_AGAIN = Duration.ofHours(24);
    private static final int MAX_REMEMBERED_IDS = 5000;
    private static final int MAX_ANSWER_FACT = 1_000_000_000;
    private static final int MAX_REPORTS = 100;
    // What is remembered about the switches is written again when it changed, and otherwise this often.
    private static final Duration REMEMBER_AGAIN = Duration.ofHours(1);
    // What is remembered is a few words. A longer file is not ours and is not read.
    private static final int MAX_REMEMBERED = 1000;

    /** Where records go when the customer's code gives no address. It is the same for every server. */
    static final String DEFAULT_ENDPOINT = "https://ingest.mindthedragons.com";
    private static final int MAX_ENDPOINT = 500;
    // A web address: "https://" or "http://" or neither, a host, a port and a path.
    private static final Pattern WEB_ADDRESS = Pattern.compile("^(?:([Hh][Tt][Tt][Pp][Ss]?)://)?([A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*|\\[::1\\])(:[0-9]{1,5})?(/[A-Za-z0-9._~%/-]*)?\\z");
    // True once the log was told about an address that cannot be used, so it is said only once. Tests set it back.
    static final AtomicBoolean TOLD_ABOUT_ENDPOINT = new AtomicBoolean();

    private static final Pattern SAFE_NAME = Pattern.compile("^[A-Za-z0-9_.$-]{1,64}\\z");
    private static final Pattern SAFE_TOOL = Pattern.compile("^[A-Za-z0-9_.-]{1,128}\\z");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Everything the Hatchling itself works out about a call. */
    static final class Facts {
        String tool = "";
        String outcome = "";
        String failureKind;
        List<InvalidInput> invalidInputs;
        Map<String, ?> inputs;
        Identity identity;
        Duration duration;
        Instant time;
        String client;
        String userAgent;
        String vendorClient;
        String serverAddress;
        AnswerFacts answer;
        Integer inputBytes;
        String errorText;
        String chat;
        String chatSource;
        boolean switches;
        Object intentText;
        Object modelText;
        Object likeText;
    }

    /** Facts about what a tool sent back. Never the answer itself. */
    static final class AnswerFacts {
        boolean empty;
        Integer items;
        int bytes;
    }

    private static final class KnownTool {
        Map<String, Object> definition;
        List<String> inputs = new ArrayList<>();
        Set<String> inputSet = new HashSet<>();
        List<String> required = new ArrayList<>();
        String version;
    }

    private static final class Queued {
        String id;
        Instant time;
        Facts facts;
        KnownTool known;
        List<InvalidInput> invalid = new ArrayList<>();
        int notInDefinition;
        Map<String, Object> given;
        List<String> givenOrder;
        Set<String> sent = new HashSet<>();
        String version;
        List<String[]> identity;
        Boolean newUser;
        String intent;
        String intentText;
        String model;
        String modelName;
        String liked;
        String errorText;
        String chat;
        String chatSource;
        String chatValue;
        List<Map<String, Object>> ids = new ArrayList<>();
    }

    private static final class Outgoing {
        final Map<String, Object> record;
        final Map<String, Object> definition;
        final String version;

        Outgoing(Map<String, Object> record, Map<String, Object> definition, String version) {
            this.record = record;
            this.definition = definition;
            this.version = version;
        }
    }

    /** Which switches are on in the app, as this copy of the server last knew it. */
    static final class SwitchesOn {
        static final SwitchesOn NONE = new SwitchesOn(false, false, false, false, false);
        final boolean intent;
        final boolean model;
        final boolean like;
        final boolean missing;
        final boolean feedback;

        SwitchesOn(boolean intent, boolean model, boolean like, boolean missing, boolean feedback) {
            this.intent = intent;
            this.model = model;
            this.like = like;
            this.missing = missing;
            this.feedback = feedback;
        }

        boolean any() {
            return intent || model || like || missing || feedback;
        }

        /** Whether something is on that the server's introduction asks agents for. */
        boolean introduces() {
            return intent || like || missing || feedback;
        }
    }

    private final String key;
    private final boolean usable;
    private final String endpoint;
    private final String address;
    private final String settingsAddress;
    private final Duration timeout;
    private final HttpClient givenClient;
    private volatile HttpClient client;
    private volatile boolean noValues;
    private volatile boolean noRealIds;
    private volatile boolean noAddress;
    private final byte[] idSecret;
    private final Supplier<Instant> now;
    private final boolean auto;

    private final Object lock = new Object();
    private Map<String, String> scrambled = new HashMap<>();
    private Map<String, Instant> namesSent = new HashMap<>();
    private Set<String> realIds = new HashSet<>();
    private Map<String, Map<String, String>> turnedOn = new HashMap<>();
    private Instant turnedOnAt;
    private boolean heard;
    private boolean intentOn;
    private boolean missingOn;
    private boolean feedbackOn;
    private boolean modelOn;
    private boolean likeOn;
    private boolean errorsOn;
    private boolean known;
    private Instant knownAt;
    private Instant askedAt;
    private Instant askFailedAt;
    private Map<String, KnownTool> tools = new HashMap<>();
    private List<Queued> queue = new ArrayList<>();
    private List<Queued> reports = new ArrayList<>();
    private int dropped;
    private String reachedAt = "";
    private Instant pausedUntil;
    private Instant pauseAskedAt;
    // Where the switches are remembered between one start and the next, and what was last written there.
    private Path memoryFile;
    private String rememberedWhat;
    private Instant rememberedAt;

    private final Object sending = new Object();
    private final BlockingQueue<Boolean> wake = new ArrayBlockingQueue<>(1);
    private volatile Thread sender;

    private static final List<Recorder> ALL = new ArrayList<>();

    Recorder(RecorderOptions options, boolean auto) {
        RecorderOptions given = options == null ? new RecorderOptions() : options;
        this.endpoint = cleanEndpoint(given.endpoint);
        this.key = given.key == null ? "" : given.key;
        // Without a key or a usable address nothing leaves this server.
        this.usable = !key.isEmpty() && endpoint != null;
        this.address = endpoint + "/v1/records";
        this.settingsAddress = endpoint + "/v1/settings";
        this.timeout = given.timeout == null || given.timeout.isZero() || given.timeout.isNegative() ? Duration.ofSeconds(10) : given.timeout;
        this.givenClient = given.httpClient;
        this.noValues = given.neverSendValues;
        this.noRealIds = given.neverSendRealIds;
        this.noAddress = given.neverSendAddress;
        this.idSecret = (given.idSecret == null || given.idSecret.isEmpty() ? key : given.idSecret).getBytes(StandardCharsets.UTF_8);
        this.now = given.now == null ? Instant::now : given.now;
        this.auto = auto;
        try {
            if (given.tools != null) learn(given.tools);
        } catch (RuntimeException problem) {
            // A list of tools that cannot be read is the same as none.
        }
        synchronized (ALL) {
            ALL.add(this);
        }
    }

    /**
     * The address to send to, made safe: "https://" is added when it is missing, "http://" becomes
     * "https://", and nothing given means the usual address. The key goes out with every request, so
     * it never travels unprotected. Only a stand-in on this same computer may be reached over "http://".
     * An address that cannot be used gives null: then nothing is sent, and the log says so once.
     */
    static String cleanEndpoint(String given) {
        String text = given == null ? "" : given.strip();
        if (text.isEmpty()) return DEFAULT_ENDPOINT;
        Matcher parts = text.length() <= MAX_ENDPOINT ? WEB_ADDRESS.matcher(text) : null;
        boolean fits = parts != null && parts.find();
        String host = fits ? parts.group(2) : "";
        boolean here = host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("[::1]");
        if (!fits || (!here && host.indexOf('.') < 0)) {
            tellAboutEndpoint();
            return null;
        }
        boolean plain = "http".equalsIgnoreCase(parts.group(1));
        String port = parts.group(3) == null ? "" : parts.group(3);
        // Port 80 is the port of "http://". It means nothing once the address is "https://".
        if (plain && !here && port.equals(":80")) port = "";
        String path = parts.group(4) == null ? "" : parts.group(4);
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') end--;
        return (plain && here ? "http://" : "https://") + host + port + path.substring(0, end);
    }

    // Says once, on standard error, that the address cannot be used. Standard output may be the
    // connection to the AI app itself, and a logger may write there. What was given is never
    // repeated: it could be the key, put in the wrong place.
    private static void tellAboutEndpoint() {
        if (!TOLD_ABOUT_ENDPOINT.compareAndSet(false, true)) return;
        try {
            System.err.println("Mind the Dragons: the \"endpoint\" setting is not a web address, so nothing is sent. Leave it out, or use " + DEFAULT_ENDPOINT);
        } catch (RuntimeException problem) {
            // Never the server's problem.
        }
    }

    /** Two servers can share one recorder. What either of them never wants sent is never sent for both. */
    void restrict(boolean values, boolean ids, boolean where) {
        synchronized (lock) {
            if (values) noValues = true;
            if (ids) noRealIds = true;
            if (where) {
                noAddress = true;
                reachedAt = "";
            }
        }
    }

    static List<Recorder> everyone() {
        synchronized (ALL) {
            return new ArrayList<>(ALL);
        }
    }

    /**
     * Tells the recorder the server's list of tools, exactly as the server gives it to AI apps. Call it
     * again whenever the list changes. Each tool is a map with "name" and "inputSchema", as MCP writes it.
     */
    public void setTools(Collection<? extends Map<String, ?>> tools) {
        try {
            List<Map<String, Object>> own = new ArrayList<>();
            if (tools != null) {
                for (Map<String, ?> tool : tools) {
                    Map<String, Object> read = Json.object(Values.own(tool));
                    if (read != null) own.add(read);
                }
            }
            learn(own);
        } catch (RuntimeException | StackOverflowError problem) {
            // Never the server's problem.
        }
    }

    /** The same, with the list given as JSON text: what the server answers to "tools/list", or the list inside it. */
    public void setTools(String json) {
        try {
            learn(Values.toolsFrom(json));
        } catch (RuntimeException | StackOverflowError problem) {
            // Never the server's problem.
        }
    }

    /** Takes a list of tools that is already the Hatchling's own. */
    void learn(List<Map<String, Object>> tools) {
        Map<String, KnownTool> next = new HashMap<>();
        for (Map<String, Object> definition : tools) {
            String name = Json.text(definition, "name");
            if (name == null) continue;
            KnownTool tool = new KnownTool();
            tool.definition = definition;
            Map<String, Object> schema = Json.object(definition, "inputSchema");
            Map<String, Object> properties = Json.object(schema, "properties");
            if (properties != null) {
                // The inputs of a tool are sent in the order its definition lists them.
                for (String input : properties.keySet()) {
                    tool.inputs.add(input);
                    tool.inputSet.add(input);
                }
            }
            List<Object> required = Json.list(schema, "required");
            if (required != null) {
                for (Object one : required) if (one instanceof String) tool.required.add((String) one);
            }
            next.put(name, tool);
        }
        synchronized (lock) {
            this.tools = next;
        }
    }

    /** Adds one call to the list in memory. Fast, and never throws. */
    public void record(Call call) {
        if (call == null) return;
        Facts facts = new Facts();
        facts.tool = call.tool == null ? "" : call.tool;
        facts.outcome = call.outcome == null ? "" : call.outcome;
        facts.failureKind = call.failureKind;
        facts.invalidInputs = call.invalidInputs;
        facts.inputs = call.inputs;
        facts.identity = call.identity;
        facts.duration = call.duration;
        facts.time = call.time;
        facts.client = call.client;
        facts.userAgent = call.userAgent;
        record(facts);
        if (auto) sendSoon();
    }

    /**
     * Notes what an agent reported through an added tool: something this server cannot do, a
     * problem, or praise. The text goes through the filter for secrets before it is kept, and it is
     * sent with the next batch only when the ingest service said moments ago that the customer has
     * the switch for that kind of report turned on. "seen" says who sent it, the way a call does.
     */
    void report(String text, String kind, Facts seen) {
        try {
            synchronized (lock) {
                if (noValues || reports.size() >= MAX_REPORTS || !(kind.equals("missing") || kind.equals("problem") || kind.equals("praise"))) return;
                String safe = Filters.safeReason(text);
                if (safe.isEmpty()) return;
                Queued item = new Queued();
                item.id = newId();
                item.time = seen.time == null ? now.get() : seen.time;
                item.intentText = safe;
                item.liked = kind;
                item.identity = cleanIdentity(seen.identity);
                item.newUser = isNewUser(seen.identity, item.time);
                String chat = cleanChat(seen.chat, seen.chatSource);
                if (chat != null) {
                    item.chat = chat;
                    item.chatSource = seen.chatSource;
                }
                if (seen.switches) {
                    item.model = "none";
                    if (seen.modelText instanceof String && !((String) seen.modelText).trim().isEmpty()) {
                        item.modelName = Filters.safeModel((String) seen.modelText);
                        item.model = item.modelName.isEmpty() ? "removed" : "given";
                    }
                }
                seen.inputs = null;
                seen.identity = null;
                seen.chat = null;
                seen.modelText = null;
                item.facts = seen;
                reports.add(item);
            }
        } catch (RuntimeException | StackOverflowError problem) {
            // Never the server's problem.
        }
    }

    /** What the switches in the app say, as this copy of the server last knew it. It only looks at what is in memory. */
    SwitchesOn listed() {
        synchronized (lock) {
            if (noValues || !knows()) return SwitchesOn.NONE;
            return new SwitchesOn(intentOn, modelOn, likeOn, missingOn, feedbackOn);
        }
    }

    /** Says whether this copy of the server knows that the switch a report belongs to is off. */
    boolean knownOff(String kind) {
        synchronized (lock) {
            if (!knows()) return false;
            return kind.equals("missing") ? !missingOn : !feedbackOn;
        }
    }

    private static boolean since(Instant then, Instant now, Duration atLeast) {
        return then == null || Duration.between(then, now).compareTo(atLeast) >= 0;
    }

    /** Says whether refresh would ask now. It only looks at what is in memory. */
    boolean refreshIsDue() {
        synchronized (lock) {
            Instant at = now.get();
            return usable && (!heard || since(turnedOnAt, at, ASK_EVERY)) && since(askedAt, at, ASK_EVERY);
        }
    }

    /** Asks the ingest service what is turned on, unless it said so or was asked a short while ago. */
    void refresh() {
        try {
            if (!refreshIsDue()) return;
            synchronized (lock) {
                askedAt = now.get();
            }
            ask(timeout);
        } catch (RuntimeException problem) {
            // Never the server's problem.
        }
    }

    /** Says how many records were given up on since the start. */
    public int dropped() {
        synchronized (lock) {
            return dropped;
        }
    }

    /** Says whether the service has paused this server: its plan takes no more records for now. */
    public boolean paused() {
        synchronized (lock) {
            return pausedNow();
        }
    }

    private boolean pausedNow() {
        return pausedUntil != null && now.get().isBefore(pausedUntil);
    }

    private boolean settingsAreFresh() {
        return heard && turnedOnAt != null && Duration.between(turnedOnAt, now.get()).compareTo(SETTINGS_FRESH) <= 0;
    }

    // Says whether this copy knows which settings are on, and came to know it in the last 30 days.
    private boolean knows() {
        return known && knownAt != null && Duration.between(knownAt, now.get()).compareTo(REMEMBERED) <= 0;
    }

    void record(Facts call) {
        try {
            synchronized (lock) {
                if (call.serverAddress != null && !call.serverAddress.isEmpty() && !noAddress) {
                    String reached = Filters.publicAddress(call.serverAddress);
                    if (!reached.isEmpty()) reachedAt = reached;
                }
                if (queue.size() >= MAX_QUEUE) {
                    dropped++;
                    return;
                }
                // A tool's name is sent as it is. Text that is not a plain name could be something an agent
                // wrote, so such a call is not recorded at all.
                if (call.tool == null || !SAFE_TOOL.matcher(call.tool).find() || !OUTCOMES.contains(call.outcome)) return;
                KnownTool tool = tools.get(call.tool);
                Queued item = new Queued();
                item.id = newId();
                item.time = call.time == null ? now.get() : call.time;
                item.known = tool;
                if (call.invalidInputs != null) {
                    for (InvalidInput one : call.invalidInputs) {
                        if (one == null) continue;
                        // Only a name that the tool's own definition contains is kept. Anything else could be text an agent wrote.
                        boolean allowed = tool != null && one.name() != null && tool.inputSet.contains(one.name()) && SAFE_NAME.matcher(one.name()).find();
                        if (!allowed || item.invalid.size() >= MAX_INVALID_INPUTS) {
                            item.notInDefinition++;
                            continue;
                        }
                        item.invalid.add(new InvalidInput(one.name(), INVALID_REASONS.contains(one.reason()) ? one.reason() : "other"));
                    }
                }
                if (call.failureKind != null && !FAILURE_KINDS.contains(call.failureKind)) call.failureKind = null;
                // The call's inputs are not kept with the facts. Only the small copy made by keepInputs is.
                keepInputs(item, call.tool, call.inputs, tool);
                item.identity = cleanIdentity(call.identity);
                item.newUser = isNewUser(call.identity, item.time);
                String chat = cleanChat(call.chat, call.chatSource);
                if (chat != null) {
                    item.chat = chat;
                    item.chatSource = call.chatSource;
                }
                // The message of a call that did not work is kept only after the filter for secrets, and not
                // at all once this copy knows that "error messages" is off, which it is unless the customer turned it on.
                if (!noValues && call.errorText != null && !call.errorText.trim().isEmpty() && (errorsOn || !knows())) {
                    String safe = Filters.safeReason(call.errorText);
                    if (!safe.isEmpty()) item.errorText = safe;
                }
                // What the switches in the app add. Each is kept only when the customer's code allows them.
                if (call.switches && !noValues) {
                    item.intent = "none";
                    if (call.intentText instanceof String && !((String) call.intentText).trim().isEmpty()) {
                        item.intentText = Filters.safeReason((String) call.intentText);
                        item.intent = item.intentText.isEmpty() ? "removed" : "given";
                    }
                    item.model = "none";
                    if (call.modelText instanceof String && !((String) call.modelText).trim().isEmpty()) {
                        item.modelName = Filters.safeModel((String) call.modelText);
                        item.model = item.modelName.isEmpty() ? "removed" : "given";
                    }
                    item.liked = likeAnswer(call.likeText);
                }
                call.inputs = null;
                call.identity = null;
                call.errorText = null;
                call.chat = null;
                call.intentText = null;
                call.modelText = null;
                call.likeText = null;
                call.invalidInputs = null;
                item.facts = call;
                queue.add(item);
            }
        } catch (RuntimeException | StackOverflowError problem) {
            synchronized (lock) {
                dropped++;
            }
        }
    }

    // Keeps a small copy of what the agent sent, in memory, until the batch has gone out. Only
    // inputs that the tool's own definition contains are kept, only text, numbers and true or
    // false, a few of them, and a long text is cut. Nothing is kept when the customer's code rules
    // values out, when the tool's definition is not known, or when the service said moments ago
    // that nothing is on for this tool.
    private void keepInputs(Queued item, String tool, Map<String, ?> given, KnownTool known) {
        if (noValues || known == null || given == null || given.isEmpty()) return;
        if (settingsAreFresh() && !turnedOn.containsKey(tool)) return;
        Map<String, Object> kept = new HashMap<>();
        List<String> order = new ArrayList<>();
        for (String name : new TreeSet<>(given.keySet())) {
            if (kept.size() >= MAX_VALUES) break;
            if (!known.inputSet.contains(name) || !SAFE_NAME.matcher(name).find()) continue;
            Object value = given.get(name);
            if (value instanceof String) kept.put(name, Filters.cutCharacters((String) value, 2 * Filters.MAX_LOOKED_AT));
            else if (value instanceof Boolean || value instanceof Number || value instanceof Json.Num) kept.put(name, value);
            else continue;
            order.add(name);
        }
        if (kept.isEmpty()) return;
        item.given = kept;
        item.givenOrder = order;
    }

    // Writes a kept value as text, the way JSON writes it.
    private static String valueText(Object value) {
        if (value instanceof String) return (String) value;
        if (value instanceof Boolean) return value.toString();
        if (value instanceof Json.Num) return ((Json.Num) value).text;
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte || value instanceof java.math.BigInteger) return value.toString();
        if (value instanceof Number) return Json.numberText(((Number) value).doubleValue());
        return String.valueOf(value);
    }

    // Reads an agent's answer to the like question. Only a 1 or a 0 counts. What the agent wrote is never sent.
    private static String likeAnswer(Object given) {
        if (given instanceof String) {
            String text = (String) given;
            if (text.length() <= 8) {
                String trimmed = text.trim();
                if (trimmed.equals("1")) return "yes";
                if (trimmed.equals("0")) return "no";
            }
        } else if (given instanceof Boolean) return ((Boolean) given) ? "yes" : "no";
        else {
            Double number = Json.number(given);
            if (number != null && number == 1) return "yes";
            if (number != null && number == 0) return "no";
        }
        return "none";
    }

    // Reads the ID of a call's chat: text of 512 characters at most, from one of the known fields. Null when there is none.
    private static String cleanChat(String chat, String source) {
        if (chat == null || chat.isEmpty() || chat.length() > 2 * MAX_ID_LENGTH || !CHAT_SOURCES.contains(source)) return null;
        String text = chat.trim();
        return text.isEmpty() || text.length() > MAX_ID_LENGTH ? null : text;
    }

    // Reads who a call is for from what the customer's code gave: "user" and "account" first, then
    // up to three IDs of the customer's own naming. A name that says it holds something private,
    // such as "email" or "token", is left out, and so is an empty or very long ID, and any text
    // that is written as a date.
    private static List<String[]> cleanIdentity(Identity given) {
        List<String[]> out = new ArrayList<>();
        if (given == null) return out;
        take(out, "user", given.user);
        take(out, "account", given.account);
        int own = 0;
        for (String name : new TreeSet<>(given.other.keySet())) {
            if (own >= MAX_OWN_IDS) break;
            if (!name.equals("user") && !name.equals("account") && take(out, name, given.other.get(name))) own++;
        }
        return out;
    }

    private static boolean take(List<String[]> out, String name, String raw) {
        if (raw == null || name == null || raw.length() > 2 * MAX_ID_LENGTH || !Filters.ID_NAME_PATTERN.matcher(name).find() || Filters.privateName(name) || Filters.saysWhenCreated(name)) return false;
        String id = raw.trim();
        if (id.isEmpty() || id.length() > MAX_ID_LENGTH || looksLikeDate(id)) return false;
        out.add(new String[] {name, id});
        return true;
    }

    private static final Pattern ISO_TIME = Pattern.compile("^([0-9]{4})-([0-9]{2})-([0-9]{2})[Tt ]([0-9]{2}):([0-9]{2})(?::([0-9]{2})(?:\\.([0-9]{1,9}))?)? ?([Zz]|[+-][0-9]{2}(?::?[0-9]{2})?)?\\z");
    private static final Pattern DATE_ONLY = Pattern.compile("^[0-9]{4}-[0-9]{2}-[0-9]{2}\\z");
    private static final Pattern HTTP_TIME = Pattern.compile("^[A-Za-z]{3}, [0-9]{1,2} [A-Za-z]{3} [0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2} (GMT|UTC|[+-][0-9]{4})\\z");

    // Says whether a text is written as a date, with or without a time of day. A date is not an ID.
    private static boolean looksLikeDate(String text) {
        String trimmed = text.trim();
        return trimmed.length() <= 40 && (DATE_ONLY.matcher(trimmed).find() || ISO_TIME.matcher(trimmed).find() || HTTP_TIME.matcher(trimmed).find());
    }

    // Says whether the user of a call is new: their account was created less than a day before the
    // call. Only the yes or no is sent, never the date. Null means it is not known.
    private static Boolean isNewUser(Identity given, Instant callAt) {
        if (given == null || given.userCreated == null) return null;
        Duration age = Duration.between(given.userCreated, callAt);
        // Two clocks never agree exactly. An account created a few minutes in the future is still believed.
        if (age.compareTo(Duration.ofMinutes(-5)) < 0) return null;
        return age.compareTo(Duration.ofHours(24)) < 0;
    }

    private static String newId() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        b[6] = (byte) ((b[6] & 0x0f) | 0x40);
        b[8] = (byte) ((b[8] & 0x3f) | 0x80);
        String hex = hex(b, 16);
        return hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16) + "-" + hex.substring(16, 20) + "-" + hex.substring(20);
    }

    static String hex(byte[] bytes, int count) {
        StringBuilder out = new StringBuilder(count * 2);
        for (int at = 0; at < count; at++) {
            out.append(Character.forDigit((bytes[at] >> 4) & 0xf, 16)).append(Character.forDigit(bytes[at] & 0xf, 16));
        }
        return out.toString();
    }

    private static String iso(Instant moment) {
        return ISO.format(moment);
    }

    static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** A fingerprint of one tool definition: the first 16 hex characters of its SHA-256. */
    static String toolVersion(Map<String, Object> definition) {
        return hex(sha256(Json.stable(definition)), 8);
    }

    // Scrambles one ID: a keyed fingerprint (HMAC-SHA-256) of the ID and its name, cut to 32 hex
    // characters. The same ID always gives the same text, and the text cannot be turned back into
    // the ID without the secret.
    private String scramble(String name, String id) {
        String what = name + "\u0000" + id;
        String before = scrambled.get(what);
        if (before != null) return before;
        String text;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            // A key cannot be empty in Java. One zero byte is what an empty key is padded to, so it gives the same result.
            mac.init(new SecretKeySpec(idSecret.length == 0 ? new byte[1] : idSecret, "HmacSHA256"));
            text = hex(mac.doFinal(("mindthedragons-id-v1\u0000" + what).getBytes(StandardCharsets.UTF_8)), 16);
        } catch (java.security.GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
        if (scrambled.size() >= MAX_REMEMBERED_IDS) scrambled = new HashMap<>();
        scrambled.put(what, text);
        return text;
    }

    // Gives the values of one call that may be sent now and have not been sent yet: an input the
    // customer turned on for every call, or one turned on for rejected calls when this call was
    // rejected because of it. Nothing is sent on what the service said a while ago. Each value goes
    // through the filter for secrets.
    private List<Map<String, Object>> valuesOf(Queued item) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (noValues || item.given == null || item.given.isEmpty() || !settingsAreFresh()) return out;
        Map<String, String> modes = turnedOn.get(item.facts.tool);
        if (modes == null || modes.isEmpty()) return out;
        for (String name : item.givenOrder) {
            if (item.sent.contains(name)) continue;
            String reason = "";
            for (InvalidInput one : item.invalid) if (one.name().equals(name)) reason = one.reason();
            // "other" means the input was only mentioned in the server's message. That is enough to
            // count the call against the input, and not enough to send its value as the rejected one.
            boolean rejected = !reason.isEmpty() && !reason.equals("other");
            String mode = modes.get(name);
            if (!"all".equals(mode) && !("rejected".equals(mode) && rejected)) continue;
            item.sent.add(name);
            String value = Filters.safeValue(name, valueText(item.given.get(name)));
            if (value.isEmpty()) continue;
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("name", name);
            one.put("value", value);
            if (rejected) one.put("rejected", true);
            out.add(one);
        }
        return out;
    }

    private static Map<String, Object> definitionOf(Queued item) {
        if (item.known == null || item.version == null) return null;
        List<String> inputs = new ArrayList<>();
        List<String> required = new ArrayList<>();
        for (String name : item.known.inputs) if (SAFE_NAME.matcher(name).find()) inputs.add(name);
        for (String name : item.known.required) if (SAFE_NAME.matcher(name).find()) required.add(name);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("v", FORMAT_VERSION);
        out.put("type", "tool_definition");
        out.put("id", "def-" + item.version);
        out.put("time", iso(item.time));
        out.put("tool", item.facts.tool);
        out.put("tool_version", item.version);
        out.put("inputs", inputs);
        out.put("required", required);
        return out;
    }

    private static Outgoing valuesRecord(Queued item, String prefix, List<Map<String, Object>> values) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("v", FORMAT_VERSION);
        record.put("type", "tool_values");
        record.put("id", prefix + "-" + item.id);
        record.put("time", iso(item.time));
        record.put("tool", item.facts.tool);
        if (item.version != null) record.put("tool_version", item.version);
        record.put("call_id", item.id);
        record.put("values", values);
        return new Outgoing(record, definitionOf(item), item.version);
    }

    // Gives the real IDs of a batch that may be sent now: for an ID the customer turned on in the
    // app, when the service said so moments ago, when it is a plain ID, and when it was not sent in
    // the last day. Each goes next to its scrambled form.
    private List<Map<String, Object>> namesOf(List<Queued> batch) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (noRealIds || realIds.isEmpty() || !settingsAreFresh()) return out;
        Set<String> taken = new HashSet<>();
        for (Queued item : batch) {
            for (int at = 0; at < item.identity.size() && at < item.ids.size(); at++) {
                String[] one = item.identity.get(at);
                if (!realIds.contains(one[0]) || !Filters.plainId(one[1])) continue;
                String value = (String) item.ids.get(at).get("value");
                String what = one[0] + "\u0000" + value;
                Instant sentAt = namesSent.get(what);
                if (taken.contains(what) || (sentAt != null && Duration.between(sentAt, now.get()).compareTo(NAMES_AGAIN) < 0)) continue;
                taken.add(what);
                Map<String, Object> name = new LinkedHashMap<>();
                name.put("name", one[0]);
                name.put("value", value);
                name.put("real", one[1]);
                out.add(name);
            }
        }
        return out;
    }

    private List<Outgoing> namesRecords(List<Map<String, Object>> names) {
        List<Outgoing> out = new ArrayList<>();
        for (int at = 0; at < names.size(); at += MAX_NAMES) {
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("v", FORMAT_VERSION);
            record.put("type", "identity_names");
            record.put("id", "idn-" + newId());
            record.put("time", iso(now.get()));
            record.put("names", new ArrayList<>(names.subList(at, Math.min(at + MAX_NAMES, names.size()))));
            out.add(new Outgoing(record, null, null));
        }
        return out;
    }

    // Notes which real IDs were sent. A real ID whose name the service no longer lists was not kept, so it is not noted.
    private void rememberNames(List<Map<String, Object>> names) {
        if (namesSent.size() + names.size() > MAX_REMEMBERED_IDS) namesSent = new HashMap<>();
        for (Map<String, Object> one : names) {
            String name = (String) one.get("name");
            if (realIds.contains(name) && settingsAreFresh()) namesSent.put(name + "\u0000" + one.get("value"), now.get());
        }
    }

    // Reads what is turned on from an answer of the ingest service. An answer without that part changes nothing.
    private void takeSettings(Map<String, Object> settings) {
        if (settings == null) return;
        Map<String, Object> listed = Json.object(settings, "values");
        List<Object> real = Json.list(settings, "real_ids");
        if (listed == null && real == null) return;
        synchronized (lock) {
            // The answer says what is on. Whatever it does not list is off: values and real IDs alike.
            realIds = new HashSet<>();
            if (real != null) {
                for (Object one : real) if (one instanceof String && Filters.ID_NAME_PATTERN.matcher((String) one).find()) realIds.add((String) one);
            }
            turnedOn = new HashMap<>();
            if (listed != null) {
                for (Map.Entry<String, Object> tool : listed.entrySet()) {
                    Map<String, String> modes = new HashMap<>();
                    Map<String, Object> inputs = Json.object(tool.getValue());
                    if (inputs != null) {
                        for (Map.Entry<String, Object> input : inputs.entrySet()) {
                            if ("all".equals(input.getValue()) || "rejected".equals(input.getValue())) modes.put(input.getKey(), (String) input.getValue());
                        }
                    }
                    turnedOn.put(tool.getKey(), modes);
                }
            }
            intentOn = Json.isTrue(settings, "intent");
            missingOn = Json.isTrue(settings, "missing");
            feedbackOn = Json.isTrue(settings, "feedback");
            modelOn = Json.isTrue(settings, "model");
            likeOn = Json.isTrue(settings, "like");
            // A word and not a yes or no: only the word this code knows turns it on.
            errorsOn = "message".equals(settings.get("errors"));
            // A moment the service names, never one further away than a little over a month: an answer
            // that is wrong cannot silence a server for good.
            Instant at = now.get();
            boolean wasPaused = pausedNow();
            pausedUntil = null;
            String until = Json.text(settings, "pause_until");
            if (until != null) {
                try {
                    Instant pause = OffsetDateTime.parse(until).toInstant();
                    Instant latest = at.plus(MAX_PAUSE);
                    pausedUntil = pause.isAfter(latest) ? latest : pause;
                } catch (RuntimeException notATime) {
                    pausedUntil = null;
                }
            }
            if (pausedNow() && !wasPaused) pauseAskedAt = at;
            turnedOnAt = at;
            heard = true;
            known = true;
            knownAt = at;
        }
    }

    // For when the service says the server's key is not valid. Nothing a switch adds is listed any more.
    private void forget() {
        synchronized (lock) {
            errorsOn = false;
            intentOn = false;
            modelOn = false;
            likeOn = false;
            missingOn = false;
            feedbackOn = false;
            known = true;
            knownAt = now.get();
        }
    }

    private static final class Answered {
        final int status;
        final Map<String, Object> answer;

        Answered(int status, Map<String, Object> answer) {
            this.status = status;
            this.answer = answer;
        }
    }

    private HttpClient client() {
        if (givenClient != null) return givenClient;
        synchronized (sending) {
            HttpClient ours = client;
            if (ours == null) client = ours = HttpClient.newBuilder().connectTimeout(timeout).build();
            return ours;
        }
    }

    // The service's answer as it arrives. It is a few lines. One that is large is not used, and what
    // is left of it is not waited for.
    private static final class Small implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> whole = new CompletableFuture<>();
        private final ByteArrayOutputStream text = new ByteArrayOutputStream();
        private Flow.Subscription from;

        @Override
        public CompletionStage<byte[]> getBody() {
            return whole;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            from = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> pieces) {
            for (ByteBuffer piece : pieces) {
                if (whole.isDone()) return;
                if (text.size() + piece.remaining() > MAX_ANSWER_BYTES) {
                    from.cancel();
                    whole.complete(null);
                    return;
                }
                byte[] some = new byte[piece.remaining()];
                piece.get(some);
                text.write(some, 0, some.length);
            }
        }

        @Override
        public void onError(Throwable problem) {
            whole.completeExceptionally(problem);
        }

        @Override
        public void onComplete() {
            whole.complete(text.toByteArray());
        }
    }

    // Sends one request. Null when the service could not be reached, or when its whole answer was
    // not there in time.
    private Answered send(String method, String to, byte[] body, Duration within) {
        CompletableFuture<HttpResponse<byte[]>> under = null;
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(to)).timeout(within)
                .header("Authorization", "Bearer " + key)
                .header("X-MTD-SDK", SDK_NAME + "/" + MindTheDragons.VERSION)
                .header("User-Agent", SDK_NAME + "/" + MindTheDragons.VERSION);
            if (body == null) request.GET();
            else {
                request.header("Content-Type", "application/json");
                String reached;
                synchronized (lock) {
                    reached = reachedAt;
                }
                if (!reached.isEmpty()) request.header("X-MTD-Address", reached);
                request.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            }
            under = client().sendAsync(request.build(), head -> new Small());
            HttpResponse<byte[]> response = under.get(within.toNanos(), TimeUnit.NANOSECONDS);
            byte[] text = response.body();
            return new Answered(response.statusCode(), text == null ? null : Json.object(Json.read(text)));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception | StackOverflowError problem) {
            return null;
        } finally {
            if (under != null && !under.isDone()) under.cancel(true);
        }
    }

    // Asks the service once what is turned on. It never throws, and it notes when it got no usable answer.
    private void ask(Duration within) {
        Instant before;
        synchronized (lock) {
            before = turnedOnAt;
        }
        Answered said = send("GET", settingsAddress, null, within);
        if (said != null && said.status >= 200 && said.status < 300 && said.answer != null) {
            takeSettings(said.answer);
            remember();
        } else if (said != null && (said.status == 401 || said.status == 403)) {
            // The key is not valid any more, for example because the server was removed in the app.
            forget();
            remember();
        }
        synchronized (lock) {
            if (turnedOnAt == before) askFailedAt = now.get();
        }
    }

    // Sends one request. Two tries: the second covers a service that was still starting.
    private boolean postOnce(List<Map<String, Object>> records) {
        Map<String, Object> whole = new LinkedHashMap<>();
        whole.put("records", records);
        byte[] body = Json.write(whole).getBytes(StandardCharsets.UTF_8);
        for (int attempt = 0; attempt < 2; attempt++) {
            Answered said = send("POST", address, body, timeout);
            if (said == null) continue;
            if (said.status >= 200 && said.status < 300) {
                if (said.answer != null) {
                    takeSettings(Json.object(said.answer, "settings"));
                    remember();
                }
                return true;
            }
            // A refusal such as a wrong key will not change on a second try.
            if (said.status < 500 && said.status != 429) return false;
        }
        return false;
    }

    // Sends records in requests that stay under the ingest service's limits. Every request starts
    // with the tool definitions its records need, because the service checks input names against
    // them. Each record keeps its id, so a request that arrives twice is counted once.
    private boolean post(List<Outgoing> out) {
        List<Map<String, Object>> records = new ArrayList<>();
        Set<String> definitions = new HashSet<>();
        int size = 0;
        for (Outgoing one : out) {
            int added = Json.write(one.record).length();
            boolean needed = one.definition != null && !definitions.contains(one.version);
            if (needed) added += Json.write(one.definition).length();
            if (!records.isEmpty() && (records.size() >= MAX_BATCH || size + added > MAX_REQUEST_CHARACTERS)) {
                if (!postOnce(records)) return false;
                records = new ArrayList<>();
                definitions = new HashSet<>();
                size = 0;
                needed = one.definition != null;
            }
            if (needed) {
                definitions.add(one.version);
                records.add(one.definition);
            }
            records.add(one.record);
            size += added;
        }
        return records.isEmpty() || postOnce(records);
    }

    /** Has the list sent on the recorder's own thread. Fast, and never blocks. */
    void sendSoon() {
        try {
            synchronized (wake) {
                if (sender == null) {
                    Thread thread = new Thread(() -> {
                        while (Thread.currentThread() == sender) {
                            try {
                                wake.take();
                                flush();
                            } catch (InterruptedException stopped) {
                                // The loop says whether there is more to do.
                            } catch (Throwable problem) {
                                // Never the server's problem.
                            }
                        }
                    }, "mindthedragons-send");
                    thread.setDaemon(true);
                    sender = thread;
                    thread.start();
                    if (auto) Core.Work.flushAtExit();
                }
            }
            wake.offer(Boolean.TRUE);
        } catch (Throwable problem) {
            // Never the server's problem.
        }
    }

    /** Ends the recorder's own thread. It starts again when there is something to send. */
    void stop() {
        synchronized (wake) {
            Thread running = sender;
            sender = null;
            if (running != null) running.interrupt();
        }
        // Its client has a thread too, which ends once nothing uses the client any more.
        client = null;
    }

    /**
     * Sends what is in the list and waits until that is done. A server does not need it: what is
     * recorded is sent in the background. Use it where the platform stops all work once an answer is
     * out, or before the program ends. It never throws.
     */
    public void flush() {
        try {
            synchronized (sending) {
                flushNow();
            }
        } catch (RuntimeException | StackOverflowError problem) {
            // Never the server's problem.
        }
    }

    private static void putText(Map<String, Object> record, String name, String value) {
        if (value != null && !value.isEmpty()) record.put(name, value);
    }

    // Who sent a call or a report: the AI app, as it names itself and as the request's headers name it.
    private static void putSender(Map<String, Object> record, Facts facts) {
        String client = headerText(facts.client).trim();
        if (!client.isEmpty()) record.put("client", cut(client, 100));
        putText(record, "user_agent", headerText(facts.userAgent));
        putText(record, "vendor_client", headerText(facts.vendorClient));
    }

    private void flushNow() {
        List<Queued> batch;
        List<Queued> told;
        boolean paused;
        boolean askPause;
        synchronized (lock) {
            batch = queue;
            queue = new ArrayList<>();
            told = reports;
            reports = new ArrayList<>();
            paused = pausedNow();
            askPause = paused && since(pauseAskedAt, now.get(), PAUSE_ASK_EVERY);
            if (askPause) pauseAskedAt = now.get();
        }
        if ((batch.isEmpty() && told.isEmpty()) || !usable) return;
        Duration quick = timeout.compareTo(ASK_BEFORE_SENDING) < 0 ? timeout : ASK_BEFORE_SENDING;
        // Paused by the service: nothing is sent.
        if (paused) {
            if (askPause) ask(quick);
            if (paused()) return;
        }
        // What a switch in the app adds is sent only when the service said moments ago that the
        // customer has it turned on. This runs after the answer has gone out, so asking first makes
        // nothing wait. It is not asked again when a question got no usable answer a short while ago.
        boolean ask;
        synchronized (lock) {
            boolean wanted = !told.isEmpty();
            for (Queued item : batch) wanted = wanted || item.intent != null || (errorsOn && item.errorText != null);
            ask = wanted && !settingsAreFresh() && since(askFailedAt, now.get(), ASK_EVERY);
            if (ask) askedAt = now.get();
        }
        if (ask) ask(quick);

        List<Outgoing> out = new ArrayList<>();
        List<Map<String, Object>> names;
        synchronized (lock) {
            boolean fresh = settingsAreFresh() && !noValues;
            boolean withIntent = intentOn && fresh;
            boolean withModel = modelOn && fresh;
            boolean withLike = likeOn && fresh;
            boolean withErrors = errorsOn && fresh;
            for (Queued item : batch) {
                // The definition of each tool goes along with every request that has a record about it.
                if (item.known != null) {
                    if (item.known.version == null) item.known.version = toolVersion(item.known.definition);
                    item.version = item.known.version;
                }
                for (String[] one : item.identity) item.ids.add(scrambledId(one[0], one[1]));
                if (item.chat != null) item.chatValue = scramble(CHAT_NAME, item.chat);
                Facts facts = item.facts;
                Map<String, Object> record = new LinkedHashMap<>();
                record.put("v", FORMAT_VERSION);
                record.put("type", "tool_call");
                record.put("id", item.id);
                record.put("time", iso(item.time));
                record.put("tool", facts.tool);
                if (item.version != null) record.put("tool_version", item.version);
                record.put("outcome", facts.outcome);
                putText(record, "failure_kind", facts.failureKind);
                if (!item.invalid.isEmpty()) {
                    List<Map<String, Object>> invalid = new ArrayList<>();
                    for (InvalidInput one : item.invalid) {
                        Map<String, Object> written = new LinkedHashMap<>();
                        written.put("name", one.name());
                        written.put("reason", one.reason());
                        invalid.add(written);
                    }
                    record.put("invalid_inputs", invalid);
                }
                if (item.notInDefinition > 0) record.put("invalid_inputs_not_in_definition", item.notInDefinition);
                if (facts.duration != null && ((!facts.duration.isZero() && !facts.duration.isNegative()) || facts.time != null)) {
                    record.put("duration_ms", Math.max(0L, (long) Math.floor(facts.duration.toNanos() / 1_000_000.0 + 0.5)));
                }
                // What a successful call sent back: only whether it was empty, how many items, and its size.
                if (facts.outcome.equals(Outcome.SUCCESS) && facts.answer != null) {
                    record.put("answer_empty", facts.answer.empty);
                    record.put("answer_bytes", Math.min(facts.answer.bytes, MAX_ANSWER_FACT));
                    if (facts.answer.items != null) record.put("answer_items", Math.min(facts.answer.items, MAX_ANSWER_FACT));
                }
                // The size of what the agent sent. Never what it sent.
                if (facts.inputBytes != null) record.put("input_bytes", Math.min(facts.inputBytes, MAX_ANSWER_FACT));
                putSender(record, facts);
                if (!item.ids.isEmpty()) {
                    record.put("identity", item.ids);
                    // "New" is said about the user, so it goes out only with the user's scrambled ID.
                    if (item.newUser != null && "user".equals(item.ids.get(0).get("name"))) record.put("new_user", item.newUser);
                }
                // Which chat the call belongs to, when the AI app says so: the scrambled ID and the field it came in.
                if (item.chat != null && item.chatValue != null) {
                    record.put("chat", item.chatValue);
                    record.put("chat_source", item.chatSource);
                }
                if (withIntent && item.intent != null) {
                    record.put("intent", item.intent);
                    if (item.intent.equals("given")) record.put("intent_text", item.intentText);
                }
                if (withModel && item.model != null) {
                    record.put("model", item.model);
                    if (item.model.equals("given")) record.put("model_name", item.modelName);
                }
                if (withLike && item.liked != null) record.put("liked", item.liked);
                // With "error messages" on: the message a call that did not work answered with, after the filter for secrets.
                if (withErrors && item.errorText != null && !facts.outcome.equals(Outcome.SUCCESS)) record.put("error_text", item.errorText);
                out.add(new Outgoing(record, definitionOf(item), item.version));
                List<Map<String, Object>> values = valuesOf(item);
                if (!values.isEmpty()) out.add(valuesRecord(item, "val", values));
            }
            // What agents reported through an added tool, when the service said moments ago that the
            // customer has the switch for that kind of report turned on. Otherwise it is thrown away here.
            if (fresh) {
                for (Queued one : told) {
                    String kind = one.liked;
                    if (kind.equals("missing") ? !missingOn : !feedbackOn) continue;
                    for (String[] id : one.identity) one.ids.add(scrambledId(id[0], id[1]));
                    Map<String, Object> record = new LinkedHashMap<>();
                    record.put("v", FORMAT_VERSION);
                    record.put("type", "agent_report");
                    record.put("id", one.id);
                    record.put("time", iso(one.time));
                    record.put("kind", kind);
                    record.put("text", one.intentText);
                    // Who sent it, as on a call: the AI app, the scrambled IDs, the chat and the model's name.
                    putSender(record, one.facts);
                    if (!one.ids.isEmpty()) {
                        record.put("identity", one.ids);
                        if (one.newUser != null && "user".equals(one.ids.get(0).get("name"))) record.put("new_user", one.newUser);
                    }
                    if (one.chat != null) {
                        record.put("chat", scramble(CHAT_NAME, one.chat));
                        record.put("chat_source", one.chatSource);
                    }
                    if (withModel && one.model != null) {
                        record.put("model", one.model);
                        if (one.model.equals("given")) record.put("model_name", one.modelName);
                    }
                    out.add(new Outgoing(record, null, null));
                }
            }
            // Real IDs the customer turned on, when the service said so moments ago.
            names = namesOf(batch);
            out.addAll(namesRecords(names));
        }

        if (!post(out)) {
            // We give up on this batch. We do not promise that every record arrives.
            synchronized (lock) {
                dropped += batch.size();
            }
            return;
        }
        List<Outgoing> late = new ArrayList<>();
        List<Map<String, Object>> lateNames;
        synchronized (lock) {
            rememberNames(names);
            // The answer may have said that the server is paused. Then nothing more is sent.
            if (pausedNow()) return;
            // The answer just said what is turned on. A value that was not sent with its call, because
            // this copy had not heard yet or had heard too long ago, is sent now. So a server never has
            // to ask first, and nothing is sent on a guess.
            for (Queued item : batch) {
                List<Map<String, Object>> values = valuesOf(item);
                if (!values.isEmpty()) late.add(valuesRecord(item, "va2", values));
            }
            lateNames = namesOf(batch);
            late.addAll(namesRecords(lateNames));
        }
        if (late.isEmpty()) return;
        boolean sent = post(late);
        synchronized (lock) {
            if (sent) rememberNames(lateNames);
        }
    }

    private Map<String, Object> scrambledId(String name, String id) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("value", scramble(name, id));
        return out;
    }

    // Keeps a header value to plain printable characters and 200 characters at most.
    private static String headerText(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder();
        for (int at = 0; at < value.length() && out.length() < 200; at++) {
            char sign = value.charAt(at);
            if (sign >= 0x20 && sign <= 0x7e) out.append(sign);
        }
        return out.toString();
    }

    static String cut(String text, int most) {
        return text.length() > most ? text.substring(0, most) : text;
    }

    // ---- What a server remembers about the switches between one start and the next ----
    //
    // A server that has just started does not know which switches are on in the Mind the Dragons
    // app until the ingest service has answered once. A server that is started for each chat, as one
    // over standard input and output is, would then never list what a switch adds. So a server that
    // allows the switches keeps which of them are on in a small file in the cache folder of the
    // computer it runs on, and a server that starts reads it at once. The file holds six yes-or-no
    // values and a time, and nothing else. What it says counts for 30 days at most, and what the
    // service says replaces it.

    /** The folder the file is kept in, the same one as in the other languages. Null when the computer has no cache folder. */
    static Path memoryFolder() {
        try {
            String system = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
            String folder;
            if (system.contains("win")) folder = System.getenv("LocalAppData");
            else if (system.contains("mac") || system.contains("darwin")) {
                String home = System.getenv("HOME");
                folder = home == null || home.isEmpty() ? null : home + "/Library/Caches";
            } else {
                folder = System.getenv("XDG_CACHE_HOME");
                if (folder == null || folder.isEmpty()) {
                    String home = System.getenv("HOME");
                    folder = home == null || home.isEmpty() ? null : home + "/.cache";
                } else if (!Paths.get(folder).isAbsolute()) folder = null;
            }
            return folder == null || folder.isEmpty() ? null : Paths.get(folder, "mindthedragons");
        } catch (RuntimeException problem) {
            return null;
        }
    }

    /**
     * Tells the recorder where to remember the switches, and reads what an earlier start knew. It
     * is called once, when the server is given to the one line, never during a call.
     */
    void useMemory(Path folder) {
        try {
            if (folder == null || noValues || !usable) return;
            // The name holds a fingerprint of the server's key, so that it cannot be guessed and holds nothing of the key.
            String name = "switches-" + hex(sha256("mindthedragons-settings-v1\n" + endpoint + "\n" + key), 16) + ".json";
            synchronized (lock) {
                memoryFile = folder.resolve(name);
                if (known) return;
                if (!Files.isRegularFile(memoryFile) || Files.size(memoryFile) > MAX_REMEMBERED) return;
                Map<String, Object> said = Json.object(Json.read(Files.readAllBytes(memoryFile)));
                Double at = said == null ? null : Json.number(said.get("at"));
                if (at == null || at <= 0) return;
                // What is remembered is not used when it is too old or says it is from the future.
                Instant when = Instant.ofEpochMilli(at.longValue());
                Duration age = Duration.between(when, now.get());
                if (age.compareTo(Duration.ofMinutes(-5)) < 0 || age.compareTo(REMEMBERED) > 0) return;
                intentOn = Json.isTrue(said, "intent");
                modelOn = Json.isTrue(said, "model");
                likeOn = Json.isTrue(said, "like");
                missingOn = Json.isTrue(said, "missing");
                feedbackOn = Json.isTrue(said, "feedback");
                errorsOn = Json.isTrue(said, "errors");
                known = true;
                knownAt = when;
            }
        } catch (Exception | StackOverflowError problem) {
            // A file that cannot be read is the same as none.
        }
    }

    // Writes which switches are on to the file. It is called after the service said so, on the
    // recorder's own thread. It writes when something changed, and otherwise once an hour. It never throws.
    private void remember() {
        try {
            Path file;
            String said;
            Instant at;
            synchronized (lock) {
                file = memoryFile;
                said = "\"intent\":" + intentOn + ",\"model\":" + modelOn + ",\"like\":" + likeOn + ",\"missing\":" + missingOn + ",\"feedback\":" + feedbackOn + ",\"errors\":" + errorsOn;
                at = now.get();
                if (file == null || (said.equals(rememberedWhat) && !since(rememberedAt, at, REMEMBER_AGAIN))) return;
            }
            Files.createDirectories(file.getParent());
            // Written under another name first, so that a server that starts never reads half a file.
            Path draft = file.resolveSibling(file.getFileName() + ".tmp");
            try {
                Files.write(draft, ("{" + said + ",\"at\":" + at.toEpochMilli() + "}").getBytes(StandardCharsets.UTF_8));
                Files.move(draft, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception problem) {
                Files.deleteIfExists(draft);
                return;
            }
            // Noted only once it is written, so that a write that failed is tried again.
            synchronized (lock) {
                rememberedWhat = said;
                rememberedAt = at;
            }
        } catch (Exception problem) {
            // Never the server's problem.
        }
    }

    @Override
    public String toString() {
        // Never the key.
        return "Recorder(" + (usable ? address : "does nothing") + ")";
    }

    static List<String> sorted(Collection<String> names) {
        String[] all = names.toArray(new String[0]);
        Arrays.sort(all);
        return Arrays.asList(all);
    }
}
