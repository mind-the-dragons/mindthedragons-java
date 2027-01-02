// Works out the facts of one tool call from the request and the answer, as MCP writes them.
//
// Everything here runs after the answer has gone out, on the Hatchling's own thread. It reads
// inputs and outputs only in memory, on the customer's server, to work out facts: which tool,
// whether the call was rejected, and which input was not valid. Only those facts are handed on.

package com.mindthedragons;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

final class Observe {
    private Observe() {
    }

    // An answer's text up to this size is read as JSON to count its items. A larger one is not.
    private static final int MAX_COUNTED_TEXT = 100 * 1024;
    // At most this many parts of an answer are looked at to work out its size. Past that, no facts are sent.
    private static final int MAX_PARTS_MEASURED = 10_000;
    // The size of what an agent sent goes out rounded up to a whole number of these.
    private static final int INPUT_SIZE_STEP = 16;
    // The most characters of a failed call's message that are handed to the recorder, which cuts and filters it.
    private static final int MAX_FAILURE = 1000;
    private static final int MAX_MESSAGE = 4000;
    // How many characters a pattern of a tool's definition may look at before it is given up on.
    private static final int MAX_PATTERN_WORK = 200_000;

    // Gives the size of a value written as JSON, worked out without writing it, so that a very
    // large answer is never copied. -1 past 10,000 parts. A list that is longer than the parts
    // still allowed is not walked at all, so the work stays small however large the value is.
    static int sizeOf(Object value) {
        return measure(value, new int[1]);
    }

    private static int measure(Object item, int[] parts) {
        if (++parts[0] > MAX_PARTS_MEASURED) return -1;
        if (item instanceof String) return ((String) item).length() + 2;
        if (item instanceof Boolean) return ((Boolean) item) ? 4 : 5;
        if (item instanceof Json.Num) return Json.numberText(((Json.Num) item).value()).length();
        if (item instanceof List) {
            List<?> list = (List<?>) item;
            if (list.size() > MAX_PARTS_MEASURED - parts[0]) return -1;
            int total = 2 + Math.max(0, list.size() - 1);
            for (Object one : list) {
                int size = measure(one, parts);
                if (size < 0) return -1;
                total += size;
            }
            return total;
        }
        if (item instanceof Map) {
            int total = 2;
            int keys = 0;
            for (Map.Entry<?, ?> one : ((Map<?, ?>) item).entrySet()) {
                int size = measure(one.getValue(), parts);
                if (size < 0) return -1;
                total += size + String.valueOf(one.getKey()).length() + 3;
                if (keys > 0) total++;
                keys++;
            }
            return total;
        }
        return 4;
    }

    // Says how many items a value holds: the length of a list, or of the only list in an object. Null when that cannot be told.
    private static Integer itemsIn(Object value) {
        if (value instanceof List) return ((List<?>) value).size();
        if (value instanceof Map) {
            int count = 0;
            int found = 0;
            for (Object one : ((Map<?, ?>) value).values()) {
                if (one instanceof List) {
                    count = ((List<?>) one).size();
                    found++;
                }
            }
            return found == 1 ? count : null;
        }
        return null;
    }

    private static final Set<String> EMPTY_TEXT = Set.of("", "[]", "{}", "null");

    // Gives facts about what a successful call sent back: whether the answer was empty, how many
    // items it held when that can be told, and its size. Only what MCP defines is looked at
    // ("content" and "structuredContent"), never words a server uses.
    static Recorder.AnswerFacts answerFactsOf(Map<String, Object> result) {
        int size = sizeOf(result);
        if (size < 0) return null;
        List<Object> content = Json.list(result, "content");
        if (content == null) content = new ArrayList<>();
        Map<String, Object> structured = Json.object(result, "structuredContent");
        Recorder.AnswerFacts facts = new Recorder.AnswerFacts();
        facts.bytes = size;
        if (structured != null) facts.items = itemsIn(structured);
        List<String> texts = new ArrayList<>();
        for (Object part : content) {
            Map<String, Object> block = Json.object(part);
            if (block != null && "text".equals(block.get("type")) && block.get("text") instanceof String) texts.add((String) block.get("text"));
        }
        if (facts.items == null && content.size() == 1 && texts.size() == 1 && texts.get(0).length() <= MAX_COUNTED_TEXT) {
            Object parsed = Json.read(texts.get(0));
            if (parsed != Json.FAILED) facts.items = itemsIn(parsed);
        }
        boolean nothingInContent = texts.size() == content.size();
        for (String text : texts) nothingInContent = nothingInContent && text.length() <= 64 && EMPTY_TEXT.contains(text.trim());
        facts.empty = (facts.items != null && facts.items == 0) || (nothingInContent && (structured == null || structured.isEmpty()));
        return facts;
    }

    // Gives the size of what the agent sent as the tool's inputs. Only this number is handed on,
    // never an input. It is rounded up, because an exact size can tell two short values apart.
    private static Integer inputSize(Object given) {
        if (given == null) return null;
        int size = sizeOf(given);
        if (size < 0) return null;
        return (int) Math.ceil(size / (double) INPUT_SIZE_STEP) * INPUT_SIZE_STEP;
    }

    // Gives the message a call that did not work answered with: the text the agent received. The
    // recorder filters it for secrets and sends it only while the customer has "error messages" on.
    private static String failureText(Map<String, Object> rpcError, Map<String, Object> result) {
        if (rpcError != null) {
            String message = Json.text(rpcError, "message");
            return message == null ? "" : Filters.cutCharacters(message, MAX_FAILURE);
        }
        List<Object> content = Json.list(result, "content");
        if (content == null || !Json.isTrue(result, "isError")) return "";
        StringBuilder text = new StringBuilder();
        for (Object part : content) {
            Map<String, Object> block = Json.object(part);
            if (block == null || !"text".equals(block.get("type")) || !(block.get("text") instanceof String)) continue;
            if (text.length() > 0) text.append(' ');
            text.append(Filters.cutCharacters((String) block.get("text"), MAX_FAILURE));
            if (text.length() >= MAX_FAILURE) break;
        }
        return Filters.cutCharacters(text.toString(), MAX_FAILURE);
    }

    // Reads what a call itself says about who sent it: the AI app's name, and the ID of the chat.
    static void sentBy(Recorder.Facts facts, Map<String, Object> params, String connected) {
        facts.client = connected;
        Map<String, Object> meta = Json.object(params, "_meta");
        if (meta == null) return;
        String name = Json.text(Json.object(meta, "io.modelcontextprotocol/clientInfo"), "name");
        if (name != null) facts.client = name;
        // The ID of the chat, from the first known field that holds one. The recorder scrambles it.
        for (String field : Recorder.CHAT_SOURCES) {
            String value = Json.text(meta, field);
            if (value != null && value.length() <= 1024 && !value.trim().isEmpty()) {
                facts.chat = value;
                facts.chatSource = field;
                return;
            }
        }
    }

    // The name of the model that made a call. An app that names its model on the call itself knows
    // it for certain, so that name goes before the one the agent wrote. Only that name is read.
    static Object modelSaid(Map<String, Object> params, Object written) {
        Map<String, Object> meta = Json.object(params, "_meta");
        Map<String, Object> turn = meta == null ? null : Json.object(meta, "x-codex-turn-metadata");
        String named = turn == null ? null : Json.text(turn, "model");
        return named != null && named.length() <= 1024 && !named.trim().isEmpty() ? named : written;
    }

    // Reads MCP's own way for a server to say "this is a long job": the answer is a task, not the
    // tool's result. Null for any other answer.
    private static String taskOutcome(Map<String, Object> result) {
        Map<String, Object> task = Json.object(result, "task");
        String taskId = Json.text(task, "taskId");
        if (!"task".equals(result.get("resultType")) && !(task != null && taskId != null && !taskId.isEmpty())) return null;
        Object status = result.get("status");
        if (task != null && task.get("status") != null) status = task.get("status");
        if ("completed".equals(status)) return Outcome.SUCCESS;
        if ("failed".equals(status)) return Outcome.ERROR;
        if ("cancelled".equals(status)) return Outcome.CANCELLED;
        if ("input_required".equals(status)) return Outcome.INPUT_REQUIRED;
        return Outcome.PENDING;
    }

    // ---- Checking what an agent sent against the tool's own definition ----

    private static final Pattern DATE_RULE = Pattern.compile("^[0-9]{4}-[0-9]{2}-[0-9]{2}\\z");
    private static final Pattern DATE_TIME_RULE = Pattern.compile("^[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]+)?([Zz]|[+-][0-9]{2}:[0-9]{2})\\z");
    private static final Map<String, Object> PATTERNS = new ConcurrentHashMap<>();
    private static final Object NO_PATTERN = new Object();

    // Compiles a pattern of a tool's definition once. A pattern Java cannot run is skipped.
    private static Pattern pattern(String source) {
        if (source.length() > 200) return null;
        Object known = PATTERNS.get(source);
        if (known == null) {
            try {
                known = Pattern.compile(source);
            } catch (RuntimeException | StackOverflowError notUsable) {
                known = NO_PATTERN;
            }
            if (PATTERNS.size() > 2000) PATTERNS.clear();
            PATTERNS.put(source, known);
        }
        return known instanceof Pattern ? (Pattern) known : null;
    }

    private static final class TooMuchWork extends RuntimeException {
        private static final long serialVersionUID = 1L;

        TooMuchWork() {
            super(null, null, false, false);
        }
    }

    // A text that counts how often it is looked at. Java's patterns can take very long on a text
    // made for that, so a pattern from a definition is given up on once it has looked too often.
    private static final class Counted implements CharSequence {
        private final String text;
        private final int[] left;

        Counted(String text, int[] left) {
            this.text = text;
            this.left = left;
        }

        @Override
        public char charAt(int index) {
            if (--left[0] < 0) throw new TooMuchWork();
            return text.charAt(index);
        }

        @Override
        public int length() {
            return text.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new Counted(text.substring(start, end), left);
        }

        @Override
        public String toString() {
            return text;
        }
    }

    // Says whether a text fits a pattern of a tool's definition. Null when that could not be worked out.
    private static Boolean fits(Pattern compiled, String text) {
        try {
            return compiled.matcher(new Counted(text, new int[] {MAX_PATTERN_WORK})).find();
        } catch (TooMuchWork | StackOverflowError givenUp) {
            return null;
        }
    }

    private static String typeOf(Object value) {
        if (value == null) return "null";
        if (value instanceof Boolean) return "boolean";
        if (value instanceof Json.Num) {
            double number = ((Json.Num) value).value();
            return number == Math.rint(number) && !Double.isInfinite(number) ? "integer" : "number";
        }
        if (value instanceof String) return "string";
        if (value instanceof List) return "array";
        return "object";
    }

    private static String breaks(Map<String, Object> rule, Object value) {
        String actual = typeOf(value);
        Object kind = rule.get("type");
        List<Object> allowed = kind instanceof String ? List.of(kind) : Json.list(kind);
        if (allowed != null) {
            boolean fits = false;
            for (Object one : allowed) fits = fits || actual.equals(one) || (actual.equals("integer") && "number".equals(one));
            if (!fits) return "wrong_type";
        }
        List<Object> options = Json.list(rule, "enum");
        if (options != null) {
            boolean found = false;
            for (Object option : options) found = found || same(option, value);
            if (!found) return "not_allowed_value";
        }
        Object fixed = rule.get("const");
        if (fixed != null && !(fixed instanceof Map) && !(fixed instanceof List) && !same(fixed, value)) return "not_allowed_value";
        if (value instanceof String) {
            String text = (String) value;
            if ("date".equals(rule.get("format")) && !DATE_RULE.matcher(text).find()) return "wrong_format";
            if ("date-time".equals(rule.get("format")) && !DATE_TIME_RULE.matcher(text).find()) return "wrong_format";
            if (rule.get("pattern") instanceof String) {
                Pattern compiled = pattern((String) rule.get("pattern"));
                if (compiled != null && Boolean.FALSE.equals(fits(compiled, Filters.cutCharacters(text, 2000)))) return "wrong_format";
            }
            double length = text.length();
            Double least = Json.number(rule.get("minLength"));
            Double most = Json.number(rule.get("maxLength"));
            if ((least != null && length < least) || (most != null && length > most)) return "out_of_range";
        }
        if (value instanceof Json.Num) {
            double given = ((Json.Num) value).value();
            Double least = Json.number(rule.get("minimum"));
            Double most = Json.number(rule.get("maximum"));
            Double above = Json.number(rule.get("exclusiveMinimum"));
            Double below = Json.number(rule.get("exclusiveMaximum"));
            if ((least != null && given < least) || (most != null && given > most) || (above != null && given <= above) || (below != null && given >= below)) return "out_of_range";
        }
        if (value instanceof List) {
            double length = ((List<?>) value).size();
            Double least = Json.number(rule.get("minItems"));
            Double most = Json.number(rule.get("maxItems"));
            if ((least != null && length < least) || (most != null && length > most)) return "out_of_range";
        }
        return null;
    }

    // Says whether two plain values are the same value.
    private static boolean same(Object option, Object value) {
        if (option == null) return value == null;
        if (option instanceof Json.Num) return value instanceof Json.Num && ((Json.Num) option).value() == ((Json.Num) value).value();
        if (option instanceof Boolean || option instanceof String) return option.equals(value);
        return false;
    }

    // Checks arguments against a tool's input definition and lists the top-level inputs that break
    // it. It covers the common rules: required, type, enum, const, format (date, date-time),
    // pattern, and the limits on numbers, text length and list length. A rule it does not know is
    // skipped, so it never reports a problem it is not sure about. It returns names and reasons,
    // never values.
    static List<InvalidInput> checkArguments(Object inputSchema, Object arguments) {
        List<InvalidInput> problems = new ArrayList<>();
        Map<String, Object> schema = Json.object(inputSchema);
        if (schema == null) return problems;
        Map<String, Object> given = Json.object(arguments);
        if (given == null) given = new HashMap<>();
        Map<String, Object> properties = Json.object(schema, "properties");
        List<Object> required = Json.list(schema, "required");
        if (required != null) {
            for (Object one : required) if (one instanceof String && !given.containsKey(one)) problems.add(new InvalidInput((String) one, "missing"));
        }
        for (String name : Recorder.sorted(given.keySet())) {
            if (properties == null || !properties.containsKey(name)) {
                // An input the tool does not have. Its name could be anything, so the recorder counts it and never sends it.
                if (Boolean.FALSE.equals(schema.get("additionalProperties"))) problems.add(new InvalidInput(name, "other"));
                continue;
            }
            Map<String, Object> rule = Json.object(properties.get(name));
            if (rule == null) continue;
            String reason = breaks(rule, given.get(name));
            if (reason != null) problems.add(new InvalidInput(name, reason));
        }
        return problems;
    }

    private static boolean isNamePart(char sign) {
        return sign == '_' || sign == '$' || (sign >= '0' && sign <= '9') || (sign >= 'A' && sign <= 'Z') || (sign >= 'a' && sign <= 'z');
    }

    // Says whether a text appears in the message on its own: "list" does not appear on its own in "list_briefs".
    private static boolean standsAlone(String message, String text) {
        if (text.isEmpty()) return false;
        for (int from = 0;;) {
            int at = message.indexOf(text, from);
            if (at < 0) return false;
            int end = at + text.length();
            boolean before = isNamePart(text.charAt(0)) && at > 0 && isNamePart(message.charAt(at - 1));
            boolean after = isNamePart(text.charAt(text.length() - 1)) && end < message.length() && isNamePart(message.charAt(end));
            if (!before && !after) return true;
            from = at + 1;
        }
    }

    // Finds the input a server's rejection is about, from the server's own message. It is only used
    // when the server itself said the inputs were not valid.
    //   - When the message mentions the name of exactly one input, that is the input.
    //   - When it mentions no input by name and quotes the value of exactly one, that is the input.
    //   - In every other case it names nothing. It does not guess.
    // The message and the values are read here, on the customer's server. Only names and reasons
    // are returned, never a value or any of the message.
    private static List<InvalidInput> namedByServer(String message, Object arguments) {
        List<InvalidInput> out = new ArrayList<>();
        Map<String, Object> given = Json.object(arguments);
        if (given == null || message == null || message.isEmpty()) return out;
        message = Filters.cutCharacters(message, MAX_MESSAGE);
        // A short name or value such as "a" or "no" would be found in almost any sentence, so it proves nothing.
        List<String> mentioned = new ArrayList<>();
        List<String> quoted = new ArrayList<>();
        for (String name : Recorder.sorted(given.keySet())) {
            if (name.length() >= 3 && standsAlone(message, name)) mentioned.add(name);
            if (given.get(name) instanceof String) {
                String value = (String) given.get(name);
                if (value.trim().length() >= 3 && value.length() <= 500 && standsAlone(message, value.trim())) quoted.add(name);
            }
        }
        if (mentioned.size() == 1) out.add(new InvalidInput(mentioned.get(0), quoted.contains(mentioned.get(0)) ? "not_allowed_value" : "other"));
        else if (mentioned.isEmpty() && quoted.size() == 1) out.add(new InvalidInput(quoted.get(0), "not_allowed_value"));
        return out;
    }

    // ---- One call ----

    /** The tool definitions a recorder knows, by tool name, as the server lists them. */
    static final class KnownTools {
        private final Recorder recorder;
        private final boolean fixed;
        private Map<String, Map<String, Object>> byName = new LinkedHashMap<>();

        KnownTools(Recorder recorder, List<Map<String, Object>> given) {
            this.recorder = recorder;
            this.fixed = given != null;
            if (given == null) return;
            for (Map<String, Object> tool : given) {
                String name = Json.text(tool, "name");
                if (name != null) byName.put(name, tool);
            }
            recorder.learn(given);
        }

        synchronized Map<String, Object> get(String name) {
            return byName.get(name);
        }

        /** Learns the tool definitions from the server's own answer to "tools/list". */
        void learn(Map<String, Object> params, Map<String, Object> result) {
            List<Object> listed = Json.list(result, "tools");
            if (listed == null || fixed) return;
            List<Map<String, Object>> all;
            synchronized (this) {
                if (params == null || params.get("cursor") == null) byName = new LinkedHashMap<>();
                for (Object item : listed) {
                    Map<String, Object> tool = Json.object(item);
                    String name = Json.text(tool, "name");
                    if (name != null) byName.put(name, tool);
                }
                all = new ArrayList<>(byName.values());
            }
            recorder.learn(all);
        }
    }

    /** One "tools/call" and its answer, however they reached us. */
    static final class CallSeen {
        Map<String, Object> params;
        Map<String, Object> result;
        Map<String, Object> rpcError;
        Duration duration;
        Instant calledAt;
        String userAgent;
        String vendorClient;
        String serverAddress;
        String client;
        Identity identity;
        // With the switches allowed: what was taken out of the call, by "intent", "model" and "like".
        boolean switches;
        Map<String, Object> taken;
    }

    /** Works out the facts of one tool call and hands them to the recorder. False when nothing was recorded. */
    static boolean recordCall(Recorder recorder, KnownTools tools, Options options, CallSeen seen) {
        String name = Json.text(seen.params, "name");
        if (name == null) return false;
        Map<String, Object> tool = tools.get(name);
        boolean known = tool != null;
        Object arguments = seen.params.get("arguments");
        boolean saysError = Json.isTrue(seen.result, "isError");
        // A failed call to a tool we do not know may be a call to a tool the server does not have. Its
        // name is then something an agent made up, and that must not be sent. So it is left out. A
        // failed call to a real tool is recorded once the server's tools are known.
        if (!known && (seen.rpcError != null || saysError)) return false;
        String outcome = Outcome.UNKNOWN;
        List<InvalidInput> invalid = new ArrayList<>();
        if (seen.rpcError != null) {
            outcome = Outcome.ERROR;
            Double code = Json.number(seen.rpcError.get("code"));
            if (code != null && code == -32602) {
                outcome = Outcome.INVALID_ARGUMENTS;
                invalid = checkArguments(tool.get("inputSchema"), arguments);
                // The inputs fit the tool's definition, and the server still rejected them. The server's
                // own message usually says which input it was.
                if (invalid.isEmpty()) invalid = namedByServer(Json.text(seen.rpcError, "message"), arguments);
            }
        } else if (seen.result != null) {
            outcome = Outcome.SUCCESS;
            if (saysError) {
                // The tool says it failed. It counts as rejected inputs only when the inputs break the tool's own definition.
                invalid = checkArguments(tool.get("inputSchema"), arguments);
                outcome = invalid.isEmpty() ? Outcome.ERROR : Outcome.INVALID_ARGUMENTS;
            } else {
                String task = taskOutcome(seen.result);
                if (task != null) outcome = task;
                else if (saysStillWorking(options, seen.result, name)) outcome = Outcome.PENDING;
            }
        }
        Recorder.Facts facts = new Recorder.Facts();
        facts.tool = name;
        facts.outcome = outcome;
        facts.duration = seen.duration;
        facts.time = seen.calledAt;
        facts.userAgent = seen.userAgent;
        facts.identity = seen.identity;
        facts.vendorClient = seen.vendorClient;
        facts.serverAddress = seen.serverAddress;
        facts.inputBytes = inputSize(arguments);
        if (outcome.equals(Outcome.INVALID_ARGUMENTS)) {
            facts.failureKind = "validation";
            facts.invalidInputs = invalid;
        }
        if (!options.neverSendValues) {
            // What the agent sent stays in the recorder's memory. A value goes out only for an input
            // the customer turned on in the app, after the filter for secrets.
            facts.inputs = Json.object(arguments);
            if (outcome.equals(Outcome.ERROR) || outcome.equals(Outcome.INVALID_ARGUMENTS)) facts.errorText = failureText(seen.rpcError, seen.result);
        }
        if (outcome.equals(Outcome.SUCCESS) && seen.result != null) facts.answer = answerFactsOf(seen.result);
        sentBy(facts, seen.params, seen.client);
        if (seen.switches) {
            // With the switches allowed, the recorder marks the call and sends what the agent added,
            // but only what the service says the customer has turned on in the app.
            facts.switches = true;
            if (seen.taken != null) {
                facts.intentText = seen.taken.get("intent");
                facts.modelText = seen.taken.get("model");
                facts.likeText = seen.taken.get("like");
            }
            facts.modelText = modelSaid(seen.params, facts.modelText);
        }
        recorder.record(facts);
        return true;
    }

    // Asks the customer's own check, when there is one. A check that throws counts as "no".
    @SuppressWarnings("unchecked")
    private static boolean saysStillWorking(Options options, Map<String, Object> result, String tool) {
        if (options.stillWorking == null) return false;
        try {
            return options.stillWorking.test((Map<String, Object>) Values.plain(result), tool);
        } catch (Throwable problem) {
            return false;
        }
    }

    // ---- Reading what went by ----

    /** Reads JSON-RPC messages from a JSON text: one message or a list of them. */
    static List<Map<String, Object>> readMessages(String text) {
        List<Map<String, Object>> out = new ArrayList<>();
        Object value = Json.read(text);
        if (value instanceof Map) out.add(Json.object(value));
        else if (value instanceof List) {
            for (Object one : (List<?>) value) if (one instanceof Map) out.add(Json.object(one));
        }
        return out;
    }

    /** The texts of the "data:" lines of one event, joined. Null when it has none. */
    static String dataOf(String event) {
        List<String> data = null;
        for (String line : event.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
            if (!line.startsWith("data:")) continue;
            if (data == null) data = new ArrayList<>();
            data.add(line.startsWith("data: ") ? line.substring(6) : line.substring(5));
        }
        return data == null ? null : String.join("\n", data);
    }

    private static final Pattern EVENT_END = Pattern.compile("\\r\\n\\r\\n|\\n\\n|\\r\\r");

    /** Reads the JSON-RPC messages of the complete events of an event stream. */
    static List<Map<String, Object>> readEvents(String text) {
        List<Map<String, Object>> out = new ArrayList<>();
        String[] events = EVENT_END.split(text, -1);
        // What comes after the last empty line is an event that has not all arrived.
        for (int at = 0; at < events.length - 1; at++) {
            String data = dataOf(events[at]);
            if (data != null) out.addAll(readMessages(data));
        }
        return out;
    }

    static boolean hasAnswer(Map<String, Object> message) {
        return message.containsKey("result") || message.containsKey("error");
    }

    /** Writes the id of a message so that the id of a request and of its answer compare as equal. "" when it has none. */
    static String idKey(Object id) {
        if (id instanceof Json.Num) return "n:" + ((Json.Num) id).text;
        if (id instanceof String) return "s:" + id;
        return "";
    }
}
