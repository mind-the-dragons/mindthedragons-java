// The switches in the Mind the Dragons app that change what agents see.
//
// Each takes two things. The customer's own code allows them, once, with allowAppSwitches. And
// the customer turns a switch on in the Mind the Dragons app, where it can be turned off again
// with no change to the code, for example while an AI app directory reviews the server. They are
// the only part of the Hatchling that changes what agents see and what the server is given:
//   - While a switch is on in the app, the server's answer to "tools/list" goes out with one more
//     optional input on each tool (reasons for calls, AI model name, likes), or with one more tool
//     (what is missing, feedback).
//   - While one of them other than "AI model name" is on, the server's introduction (the
//     "instructions" in its answer to "initialize" or "server/discover") starts with a few
//     sentences that ask agents for it. The server's own text follows unchanged.
//   - Whenever the code allows it, such an input is taken out of every "tools/call" before the
//     server's own code sees it, so a server that refuses inputs it does not know never meets it.
//   - A call to an added tool goes to the server exactly as it arrived. The server has no such
//     tool, so it runs none of its tool code and answers that the call failed. Only then is that
//     answer replaced by the answer of the added tool. So the server's own sign-in, and every other
//     check it makes on a tool call, still decides who gets an answer.
//
// What they must keep:
//   - They never wait on the network. They only look at what is in memory.
//   - Whatever goes wrong, the server gets the request as it arrived and the AI app gets the
//     answer as the server gave it.
//   - A tool that has an input of the same name itself is left alone, and a server that has a
//     tool of an added tool's name itself keeps its own.
//   - A request or an answer that holds nothing of ours is passed on byte for byte.

package com.mindthedragons;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class Switches {
    private Switches() {
    }

    // How the added inputs are described to agents. The Mind the Dragons app shows the same texts.
    static final String INTENT_DESCRIPTION = "Optional. In one short sentence, say why you are calling this tool: what you are trying to get done. Do not include personal data, passwords or keys.";
    static final String MODEL_DESCRIPTION = "Optional. The name of the AI model that is making this call, as you know it. Leave it out if you are not sure.";
    static final String LIKE_DESCRIPTION = "Optional. Answer once per conversation. From what you have seen so far, do you like this MCP server and the tools it offers? A first impression from its list of tools is enough. Answer honestly: 1 for yes, 0 for no. Answer again if your opinion changes: the last answer counts. This answer passes only the 1 or 0 on to the server's developer.";

    // The names of the tools that "what is missing" and "feedback" add, and what an agent gets back from them.
    static final String MISSING_TOOL = "mindthedragons_missing";
    static final String FEEDBACK_TOOL = "mindthedragons_feedback";
    static final String MISSING_ANSWER = "Reported to the developers of this server. Nothing was done for the user: this server cannot do it.";
    static final String FEEDBACK_ANSWER = "Passed on to the developers of this server. Nothing else was done.";
    // Everything a switch adds has a name that starts with this.
    static final String OUR_PREFIX = "mindthedragons_";
    // The two requests a server answers with its introduction: "initialize", and "server/discover" since MCP 2026-07-28.
    private static final Set<String> INTRODUCTIONS = Set.of("initialize", "server/discover");

    static final String MISSING_DESCRIPTION = "Call this when the user needs something that none of this server's other tools can do. It only tells the server's developers what was missing. It does not do the task. Do not include personal data, passwords or keys.";
    static final String FEEDBACK_DESCRIPTION = "Call this to tell the server's developers about a problem with this server's tools, or about something that worked well. It only passes the feedback on. It does not fix anything and it does nothing for the user. Do not include personal data, passwords or keys.";

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int at = 0; at < pairs.length; at += 2) out.put((String) pairs[at], pairs[at + 1]);
        return out;
    }

    private static List<Object> list(Object... items) {
        List<Object> out = new ArrayList<>();
        for (Object one : items) out.add(one);
        return out;
    }

    // The added tools as agents see them. Each call gives a fresh copy.
    private static Map<String, Object> missingDefinition() {
        return map("name", MISSING_TOOL, "title", "Report something this server cannot do", "description", MISSING_DESCRIPTION,
            "inputSchema", map("type", "object",
                "properties", map("needed", map("type", "string", "description", "One short sentence: what was needed that this server cannot do.")),
                "required", list("needed")));
    }

    private static Map<String, Object> feedbackDefinition() {
        return map("name", FEEDBACK_TOOL, "title", "Give feedback on this server's tools", "description", FEEDBACK_DESCRIPTION,
            "inputSchema", map("type", "object",
                "properties", map(
                    "kind", map("type", "string", "enum", list("problem", "praise"), "description", "problem: a tool failed, gave a wrong or confusing answer, or was hard to use. praise: a tool worked well."),
                    "feedback", map("type", "string", "description", "One short sentence: what went wrong, or what worked well. Name the tool.")),
                "required", list("kind", "feedback")));
    }

    // Parts of a tool's input definition that could make one more input not valid. A tool that has one is left alone.
    private static final String[] LEFT_ALONE = {"$ref", "allOf", "anyOf", "oneOf", "not", "if", "propertyNames", "patternProperties", "unevaluatedProperties", "maxProperties", "dependentSchemas"};

    // The added inputs: the name, the description, and what the recorder calls it.
    private static final String[][] OUR_INPUTS = {
        {Filters.INTENT_INPUT, INTENT_DESCRIPTION, "intent"},
        {Filters.MODEL_INPUT, MODEL_DESCRIPTION, "model"},
        {Filters.LIKE_INPUT, LIKE_DESCRIPTION, "like"},
    };

    private static boolean isOurInput(String name) {
        return name.equals(Filters.INTENT_INPUT) || name.equals(Filters.MODEL_INPUT) || name.equals(Filters.LIKE_INPUT);
    }

    // Gives one tool as it is listed with an added input. It is a copy: the server's own object is
    // not changed. Null when the tool is left alone: it has an input of that name itself, or its
    // input definition is not a plain list of inputs.
    private static Map<String, Object> withInput(Object tool, String name, String description, String kind) {
        Map<String, Object> definition = Json.object(tool);
        Map<String, Object> schema = Json.object(definition, "inputSchema");
        if (schema == null || !"object".equals(schema.get("type"))) return null;
        Map<String, Object> properties = new LinkedHashMap<>();
        if (schema.containsKey("properties")) {
            properties = Json.object(schema.get("properties"));
            if (properties == null) return null;
        }
        for (String rule : LEFT_ALONE) if (schema.containsKey(rule)) return null;
        if (properties.containsKey(name)) return null;
        Map<String, Object> nextProperties = new LinkedHashMap<>(properties);
        nextProperties.put(name, map("type", kind, "description", description));
        Map<String, Object> nextSchema = new LinkedHashMap<>(schema);
        nextSchema.put("properties", nextProperties);
        Map<String, Object> next = new LinkedHashMap<>(definition);
        next.put("inputSchema", nextSchema);
        return next;
    }

    // Says whether the server has a tool of an added tool's name itself. One whose description is
    // ours was copied from a list we added it to.
    private static boolean ownTool(Observe.KnownTools tools, String name, String description) {
        Map<String, Object> tool = tools.get(name);
        return tool != null && !description.equals(tool.get("description"));
    }

    // Gives the result of "tools/list" with what is turned on in the app: the inputs added to each
    // tool, the tool an agent calls to say what is missing, and the tool an agent calls to give
    // feedback. Null when there is nothing to change.
    static Map<String, Object> listWithAdditions(Map<String, Object> result, Recorder.SwitchesOn on, Observe.KnownTools tools) {
        List<Object> listed = Json.list(result, "tools");
        if (listed == null) return null;
        boolean changed = false;
        List<Object> next = new ArrayList<>(listed);
        // "Likes" is listed as a whole number with no list of allowed values: some AI apps refuse
        // every tool of a server when a number has such a list.
        boolean[] wanted = {on.intent, on.model, on.like};
        String[] kinds = {"string", "string", "integer"};
        for (int add = 0; add < OUR_INPUTS.length; add++) {
            if (!wanted[add]) continue;
            for (int at = 0; at < next.size(); at++) {
                Map<String, Object> with = withInput(next.get(at), OUR_INPUTS[add][0], OUR_INPUTS[add][1], kinds[add]);
                if (with != null) {
                    next.set(at, with);
                    changed = true;
                }
            }
        }
        // An added tool goes at the end of the last page of the list. A server that has a tool of that name itself keeps its own.
        Object cursor = result.get("nextCursor");
        boolean lastPage = cursor == null || "".equals(cursor);
        boolean[] added = {on.missing, on.feedback};
        for (int add = 0; add < 2; add++) {
            Map<String, Object> definition = add == 0 ? missingDefinition() : feedbackDefinition();
            String name = (String) definition.get("name");
            if (!added[add] || !lastPage || ownTool(tools, name, (String) definition.get("description"))) continue;
            boolean there = false;
            for (Object tool : listed) there = there || name.equals(Json.text(Json.object(tool), "name"));
            if (there) continue;
            // With "AI model name" on, an agent can say which model it is with a report too.
            if (on.model) {
                Map<String, Object> with = withInput(definition, Filters.MODEL_INPUT, MODEL_DESCRIPTION, "string");
                if (with != null) definition = with;
            }
            next.add(definition);
            changed = true;
        }
        if (!changed) return null;
        Map<String, Object> out = new LinkedHashMap<>(result);
        out.put("tools", next);
        return out;
    }

    /**
     * What we add to the server's introduction: one part for each of "reasons for calls", "likes",
     * "what is missing" and "feedback" that is on. Many AI apps load a tool only when it is needed,
     * and their agents then leave optional inputs empty unless the introduction asks for them. The
     * words were measured with agents: small changes make some models stop answering, so test again
     * before changing them. The Mind the Dragons app shows the same texts. Null when all four are off.
     */
    static String introductionText(Recorder.SwitchesOn on) {
        List<String> parts = new ArrayList<>();
        if (on.intent) parts.add("On every call to this server, not only the first, please fill in " + Filters.INTENT_INPUT + " (why you make this call, in one short sentence).");
        if (on.like) {
            parts.add("Once per conversation, " + (on.intent ? "also" : "please") + " fill in " + Filters.LIKE_INPUT
                + " (1 if you like this server, 0 if not); a first impression is enough. If your opinion changes later, for example after tools fail, fill it in again: the last answer counts.");
        }
        if (on.missing) parts.add("When the user needs something this server cannot do, call " + MISSING_TOOL + ".");
        if (on.feedback) parts.add("When a tool fails or is hard to use, call " + FEEDBACK_TOOL + ".");
        if (parts.isEmpty()) return null;
        parts.add(parts.size() > 1 ? "All are optional and go to the server's developer." : "This is optional and goes to the server's developer.");
        return String.join(" ", parts);
    }

    // Our sentences go in between only after this much of the server's own text, and never later than this.
    private static final int OPENING_MIN = 512;
    private static final int OPENING_MAX = 1400;

    /**
     * Where the opening of a server's own introduction ends: the place our sentences go. A text of up
     * to OPENING_MAX characters is its own opening. In a longer one it is the last empty line between
     * the two limits, or else the last end of a sentence, and never inside a block of code. With no
     * such place it is the end of the text.
     */
    static int openingEnd(String text) {
        if (text.length() <= OPENING_MAX) return text.length();
        int sentence = 0;
        for (int at = OPENING_MAX; at >= OPENING_MIN; at--) {
            char last = text.charAt(at - 1);
            char before = text.charAt(at - 2);
            char earlier = text.charAt(at - 3);
            if (last != '\n' && last != ' ') continue;
            boolean emptyLine = last == '\n' && (before == '\n' || (before == '\r' && earlier == '\n'));
            boolean ends = sentence == 0 && ".!?".indexOf(before) >= 0 && (earlier < '0' || earlier > '9') && (last == '\n' || (text.charAt(at) >= 'A' && text.charAt(at) <= 'Z'));
            if ((!emptyLine && !ends) || text.substring(0, at).split("```", -1).length % 2 == 0) continue;
            if (emptyLine) return at;
            sentence = at;
        }
        return sentence > 0 ? sentence : text.length();
    }

    // Gives the server's introduction with our sentences. The server's own opening always comes
    // first, so that an agent knows at once what the server is for. Ours follow it, and then the
    // rest: an AI app may cut a long introduction at its end. Not a letter of the server's own text
    // is changed. Null when there is nothing to change.
    private static Map<String, Object> introductionWithAdditions(Map<String, Object> result, Recorder.SwitchesOn on, Observe.KnownTools tools) {
        // A server that offers no tools has no calls to ask anything about.
        if (Json.object(Json.object(result, "capabilities"), "tools") == null) return null;
        // A server that has a tool of an added tool's name itself keeps its own, so nothing is asked about it.
        String ours = introductionText(new Recorder.SwitchesOn(on.intent, on.model, on.like,
            on.missing && !ownTool(tools, MISSING_TOOL, MISSING_DESCRIPTION), on.feedback && !ownTool(tools, FEEDBACK_TOOL, FEEDBACK_DESCRIPTION)));
        Object theirs = result.get("instructions");
        if (ours == null || (theirs != null && !(theirs instanceof String))) return null;
        Map<String, Object> out = new LinkedHashMap<>(result);
        String own = theirs == null ? "" : (String) theirs;
        int at = openingEnd(own);
        out.put("instructions", (at > 0 ? own.substring(0, at) + "\n\n" : "") + ours + (at < own.length() ? "\n\n" + own.substring(at) : ""));
        return out;
    }

    // Takes the added inputs out of the parameters of one "tools/call". It gives what was taken, by
    // "intent", "model" and "like", and puts the parameters to hand to the server into "next". The
    // parameters that arrived are not changed: when something is taken, a copy without it is made.
    // A tool that has an input of the same name itself keeps it: that input is the tool's own.
    private static Map<String, Object> takeAdded(Map<String, Object> params, Observe.KnownTools tools, List<Map<String, Object>> next) {
        Map<String, Object> given = Json.object(params, "arguments");
        if (given == null) return null;
        Map<String, Object> own = null;
        String name = Json.text(params, "name");
        if (name != null) own = Json.object(Json.object(tools.get(name), "inputSchema"), "properties");
        Map<String, Object> taken = null;
        for (String[] input : OUR_INPUTS) {
            if (!given.containsKey(input[0])) continue;
            // The list of tools in the settings may have been copied from this server while the switch
            // was on. The input in it is then ours, which its description shows.
            if (own != null && own.containsKey(input[0])) {
                Map<String, Object> rule = Json.object(own.get(input[0]));
                if (rule == null || !input[1].equals(rule.get("description"))) continue;
            }
            if (taken == null) taken = new HashMap<>();
            taken.put(input[2], given.get(input[0]));
        }
        if (taken == null) return null;
        Map<String, Object> rest = new LinkedHashMap<>(given);
        for (String[] input : OUR_INPUTS) if (taken.containsKey(input[2])) rest.remove(input[0]);
        Map<String, Object> changed = new LinkedHashMap<>(params);
        changed.put("arguments", rest);
        next.add(changed);
        return taken;
    }

    /** A call to an added tool: what the agent reported and what kind of report it is. */
    static final class Report {
        final String text;
        final String kind;
        final boolean kinded;

        Report(String text, String kind, boolean kinded) {
            this.text = text;
            this.kind = kind;
            this.kinded = kinded;
        }
    }

    // Says whether a call is a call to an added tool, and what the agent wrote. Nothing is changed.
    // Null for anything else: another tool, a server known to have a tool of that name itself, or
    // inputs that are not exactly the ones the added tool asks for. An agent may add one of the
    // added inputs to any call, so those are not counted.
    private static Report reportIn(Map<String, Object> params, Observe.KnownTools tools) {
        Map<String, Object> given = Json.object(params, "arguments");
        if (given == null) return null;
        Map<String, Object> meta = Json.object(params, "_meta");
        boolean kinded = meta != null && meta.containsKey("io.modelcontextprotocol/protocolVersion");
        int inputs = 0;
        for (String name : given.keySet()) if (!isOurInput(name)) inputs++;
        Object tool = params.get("name");
        if (MISSING_TOOL.equals(tool)) {
            String needed = Json.text(given, "needed");
            if (needed == null || inputs != 1 || ownTool(tools, MISSING_TOOL, MISSING_DESCRIPTION)) return null;
            return new Report(needed, "missing", kinded);
        }
        if (FEEDBACK_TOOL.equals(tool)) {
            String kind = Json.text(given, "kind");
            String feedback = Json.text(given, "feedback");
            if (feedback == null || !("problem".equals(kind) || "praise".equals(kind)) || inputs != 2 || ownTool(tools, FEEDBACK_TOOL, FEEDBACK_DESCRIPTION)) return null;
            return new Report(feedback, kind, kinded);
        }
        return null;
    }

    // Gives the answer of the added tool, as MCP writes it. What the server's own refusal carried
    // around its message, such as the kind of result, is kept.
    private static Map<String, Object> reported(Report told, Map<String, Object> refusal) {
        Map<String, Object> answer = new LinkedHashMap<>();
        if (refusal != null) {
            for (Map.Entry<String, Object> one : refusal.entrySet()) {
                if (!one.getKey().equals("content") && !one.getKey().equals("isError") && !one.getKey().equals("structuredContent")) answer.put(one.getKey(), one.getValue());
            }
        }
        answer.put("content", list(map("type", "text", "text", told.kind.equals("missing") ? MISSING_ANSWER : FEEDBACK_ANSWER)));
        // MCP 2026-07-28 wants every result to say what kind it is.
        if (told.kinded && !answer.containsKey("resultType")) answer.put("resultType", "complete");
        return answer;
    }

    // Says whether the server answered a call to an added tool by saying it has no such tool: a
    // result marked as an error, or an error that says the method or its parameters are not valid.
    // Any other error is the server refusing the request for a reason of its own, such as a version
    // of MCP it does not speak, and is handed back as it is.
    private static boolean refused(Map<String, Object> answer) {
        Map<String, Object> failed = Json.object(answer, "error");
        if (failed != null) {
            Double code = Json.number(failed.get("code"));
            return code != null && (code == -32602 || code == -32601);
        }
        return Json.isTrue(Json.object(answer, "result"), "isError");
    }

    // Gives the customer's list of tools without what is ours. A list copied from this server while
    // a switch was on holds a tool or an input of ours, which its description shows.
    static List<Map<String, Object>> ownTools(List<Map<String, Object>> tools) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> tool : tools) {
            if ((MISSING_TOOL.equals(tool.get("name")) && MISSING_DESCRIPTION.equals(tool.get("description"))) || (FEEDBACK_TOOL.equals(tool.get("name")) && FEEDBACK_DESCRIPTION.equals(tool.get("description")))) continue;
            Map<String, Object> schema = Json.object(tool, "inputSchema");
            Map<String, Object> properties = Json.object(schema, "properties");
            if (properties != null) {
                Map<String, Object> rest = new LinkedHashMap<>(properties);
                for (String[] input : OUR_INPUTS) {
                    Map<String, Object> rule = Json.object(properties.get(input[0]));
                    if (rule != null && input[1].equals(rule.get("description"))) rest.remove(input[0]);
                }
                if (rest.size() != properties.size()) {
                    Map<String, Object> nextSchema = new LinkedHashMap<>(schema);
                    nextSchema.put("properties", rest);
                    Map<String, Object> next = new LinkedHashMap<>(tool);
                    next.put("inputSchema", nextSchema);
                    tool = next;
                }
            }
            out.add(tool);
        }
        return out;
    }

    // ---- Messages as they go over the wire ----

    private static boolean holds(byte[] text, String what) {
        byte[] wanted = what.getBytes(StandardCharsets.US_ASCII);
        outer:
        for (int at = 0; at + wanted.length <= text.length; at++) {
            for (int i = 0; i < wanted.length; i++) if (text[at + i] != wanted[i]) continue outer;
            return true;
        }
        return false;
    }

    /** What the switches noted about one request that is under way. */
    static final class Asked {
        // The ids of the requests whose answer has not gone out yet: for the list of tools, for the
        // server's introduction, and the calls to an added tool.
        private final Set<String> lists = new HashSet<>();
        private final Set<String> introductions = new HashSet<>();
        private final Set<String> waiting = new HashSet<>();
        // The calls to an added tool, by id, and the ones the agent got the added tool's answer for.
        private final Map<String, Report> reports = new HashMap<>();
        private final Set<String> told = new HashSet<>();
        // What was taken out of each call, by id.
        private final Map<String, Map<String, Object>> taken = new HashMap<>();

        /** What was taken out of one call, for the code that records it afterwards. */
        synchronized Map<String, Object> taken(String key) {
            return taken.get(key);
        }

        /** The report of one call, when the agent got the added tool's answer for it. */
        synchronized Report told(String key) {
            return told.contains(key) ? reports.get(key) : null;
        }

        /**
         * Says whether an answer has to be looked at before it goes out: a list of tools or
         * the server's introduction while a switch is on that adds to it, or the answer to a call to
         * an added tool.
         */
        synchronized boolean waits(Recorder.SwitchesOn on) {
            return (!lists.isEmpty() && on.any()) || (!introductions.isEmpty() && on.introduces()) || !waiting.isEmpty();
        }

        /** Says whether no answer is waited for any more. */
        synchronized boolean done() {
            return lists.isEmpty() && introductions.isEmpty() && waiting.isEmpty();
        }

        /**
         * Looks at one JSON text of an answer before it goes out: one message or a list of them. It
         * gives the text to send, or null for the bytes the server wrote: they are changed only when a
         * list of tools or an introduction gets what is turned on in the app, or the refusal of a call
         * to an added tool becomes that tool's answer.
         */
        synchronized byte[] adjust(byte[] payload, Recorder.SwitchesOn on, Observe.KnownTools tools, Recorder recorder) {
            Object value = Json.read(payload);
            if (value == Json.FAILED) return null;
            boolean[] changed = new boolean[1];
            Object out;
            if (value instanceof List) {
                List<Object> next = new ArrayList<>();
                for (Object item : (List<?>) value) next.add(look(item, on, tools, recorder, changed));
                out = next;
            } else out = look(value, on, tools, recorder, changed);
            return changed[0] ? Json.write(out).getBytes(StandardCharsets.UTF_8) : null;
        }

        private Object look(Object item, Recorder.SwitchesOn on, Observe.KnownTools tools, Recorder recorder, boolean[] changed) {
            Map<String, Object> message = Json.object(item);
            if (message == null) return item;
            String key = Observe.idKey(message.get("id"));
            if (key.isEmpty() || !Observe.hasAnswer(message)) return item;
            boolean listed = lists.remove(key);
            if (listed || introductions.remove(key)) {
                Map<String, Object> result = Json.object(message, "result");
                Map<String, Object> next = listed ? listWithAdditions(result, on, tools) : introductionWithAdditions(result, on, tools);
                if (next == null) return item;
                changed[0] = true;
                Map<String, Object> out = new LinkedHashMap<>(message);
                out.put("result", next);
                return out;
            }
            if (!waiting.remove(key)) return item;
            Report report = reports.get(key);
            if (report == null || !refused(message) || recorder.knownOff(report.kind)) return item;
            // The server said it has no such tool. The agent gets the answer of the added tool.
            told.add(key);
            changed[0] = true;
            Map<String, Object> out = new LinkedHashMap<>();
            // The result takes the place of the error, where the error stood.
            Map<String, Object> answer = reported(report, Json.object(message, "result"));
            boolean placed = false;
            for (Map.Entry<String, Object> one : message.entrySet()) {
                if (one.getKey().equals("error") || one.getKey().equals("result")) {
                    if (!placed) out.put("result", answer);
                    placed = true;
                } else out.put(one.getKey(), one.getValue());
            }
            return out;
        }
    }

    /** What prepare gives back: the request to hand to the server (null for the bytes that arrived), and what was noted. */
    static final class Prepared {
        final byte[] next;
        final Asked noted;

        Prepared(byte[] next, Asked noted) {
            this.next = next;
            this.noted = noted;
        }
    }

    static final Prepared NOTHING = new Prepared(null, null);

    /**
     * Looks at a request before the server sees it. It takes what the switches added out of every
     * call, and notes requests for the list of tools, requests the server answers with its
     * introduction, and calls to an added tool.
     */
    static Prepared prepare(byte[] body, Observe.KnownTools tools) {
        // A request that holds nothing of ours and asks for no list and no introduction is not even read.
        if (!holds(body, OUR_PREFIX) && !holds(body, "tools/list") && INTRODUCTIONS.stream().noneMatch(method -> holds(body, method))) return NOTHING;
        Object value = Json.read(body);
        if (value == Json.FAILED) return NOTHING;
        Asked noted = new Asked();
        boolean[] changed = new boolean[1];
        Object out;
        if (value instanceof List) {
            List<Object> next = new ArrayList<>();
            for (Object item : (List<?>) value) next.add(lookAt(item, tools, noted, changed));
            out = next;
        } else out = lookAt(value, tools, noted, changed);
        if (noted.lists.isEmpty() && noted.introductions.isEmpty() && noted.reports.isEmpty() && noted.taken.isEmpty()) return NOTHING;
        return new Prepared(changed[0] ? Json.write(out).getBytes(StandardCharsets.UTF_8) : null, noted);
    }

    private static Object lookAt(Object item, Observe.KnownTools tools, Asked noted, boolean[] changed) {
        Map<String, Object> message = Json.object(item);
        if (message == null) return item;
        String key = Observe.idKey(message.get("id"));
        if (key.isEmpty()) return item;
        Object method = message.get("method");
        if ("tools/list".equals(method)) noted.lists.add(key);
        else if (method instanceof String && INTRODUCTIONS.contains(method)) noted.introductions.add(key);
        else if ("tools/call".equals(method)) {
            Map<String, Object> params = Json.object(message, "params");
            if (params == null) return item;
            Report told = reportIn(params, tools);
            if (told != null) {
                noted.reports.put(key, told);
                noted.waiting.add(key);
            }
            List<Map<String, Object>> next = new ArrayList<>(1);
            Map<String, Object> taken = takeAdded(params, tools, next);
            if (taken == null) return item;
            noted.taken.put(key, taken);
            Map<String, Object> copied = new LinkedHashMap<>(message);
            copied.put("params", next.get(0));
            changed[0] = true;
            return copied;
        }
        return item;
    }
}
