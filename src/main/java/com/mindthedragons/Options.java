package com.mindthedragons;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/**
 * The settings of the one line. They are the same for every kind of server.
 *
 * <pre>new Options().key(System.getenv("MINDTHEDRAGONS_KEY"))</pre>
 */
public final class Options {
    String key;
    String endpoint;
    List<Map<String, Object>> tools;
    String path;
    Supplier<Identity> identify;
    String idSecret;
    BiPredicate<Map<String, Object>, String> stillWorking;
    boolean allowAppSwitches;
    boolean neverSendValues;
    boolean neverSendRealIds;
    boolean neverSendAddress;
    Duration timeout;
    HttpClient httpClient;

    public Options() {
    }

    /** The key for this server. With no key the Hatchling does nothing. */
    public Options key(String key) {
        this.key = key;
        return this;
    }

    /** The address to send to. Leave it out: the usual address is then used. */
    public Options endpoint(String endpoint) {
        this.endpoint = endpoint;
        return this;
    }

    /**
     * The server's list of tools as JSON text: what it answers to "tools/list", or the list inside
     * it. Optional: without it the tools are read from the server's own answers to "tools/list".
     */
    public Options tools(String json) {
        try {
            this.tools = Values.toolsFrom(json);
        } catch (RuntimeException | StackOverflowError problem) {
            this.tools = null;
        }
        return this;
    }

    /** The server's list of tools. Each tool is a map with "name" and "inputSchema", as MCP writes it. Optional. */
    public Options tools(Collection<? extends Map<String, ?>> tools) {
        try {
            this.tools = Values.toolsFrom(tools);
        } catch (RuntimeException | StackOverflowError problem) {
            this.tools = null;
        }
        return this;
    }

    /**
     * For a server on the web: says which requests are looked at, only those to this path.
     * Default: paths that end in "/mcp", and requests that an AI app marks as MCP in their headers.
     */
    public Options path(String path) {
        this.path = path;
        return this;
    }

    /**
     * Says who the calls are for, on a server that is not reached over the web. Optional. It runs
     * after the answer has gone out, so it adds no waiting. Each ID is scrambled on this server
     * before it is sent. If it throws, or takes longer than two seconds, the call is recorded
     * without IDs. A server on the web gives its own to the filter instead, which is handed the request.
     */
    public Options identify(Supplier<Identity> identify) {
        this.identify = identify;
        return this;
    }

    /**
     * A secret of your own that IDs are scrambled with. Optional. Without it the server's key is
     * used, and the scrambled IDs start over when that key is replaced.
     */
    public Options idSecret(String secret) {
        this.idSecret = secret;
        return this;
    }

    /**
     * For a server with long jobs that has its own way of answering "still working". It is given a
     * tool's answer as MCP writes it and the tool's name, and says whether the job is not finished
     * yet. Not needed for servers that use MCP's own tasks.
     */
    public Options stillWorking(BiPredicate<Map<String, Object>, String> check) {
        this.stillWorking = check;
        return this;
    }

    /**
     * Allows the switches in the Mind the Dragons app that add an input or a tool to this server:
     * likes, reasons for calls, AI model name, what is missing and feedback. Each is turned on and
     * off in the app. Without it nothing ever touches a request or an answer. While likes, reasons
     * for calls, what is missing or feedback is on, the introduction this server sends to an AI app
     * that connects ("instructions") also has a few sentences that ask agents for them. They come
     * after your own opening lines. Your own text is not changed.
     */
    public Options allowAppSwitches(boolean allow) {
        this.allowAppSwitches = allow;
        return this;
    }

    /**
     * Makes sure no value an agent sends and no error message ever leaves this server, whatever is
     * turned on in the Mind the Dragons app. It also rules out the switches that add an input or a tool.
     */
    public Options neverSendValues(boolean never) {
        this.neverSendValues = never;
        return this;
    }

    /** Makes sure no ID ever leaves this server unscrambled. */
    public Options neverSendRealIds(boolean never) {
        this.neverSendRealIds = never;
        return this;
    }

    /** Makes sure nothing about where this server is reached is sent. */
    public Options neverSendAddress(boolean never) {
        this.neverSendAddress = never;
        return this;
    }

    /** How long one try at sending may take. Default 10 seconds. Sending happens after the answer has gone out. */
    public Options timeout(Duration timeout) {
        this.timeout = timeout;
        return this;
    }

    /** Replaces the client records are sent with. Optional. */
    public Options httpClient(HttpClient client) {
        this.httpClient = client;
        return this;
    }

    /** Whether records can be sent with these settings: there is a key, and the address is not a wrong one. */
    boolean usable() {
        return key != null && !key.isEmpty() && Recorder.cleanEndpoint(endpoint) != null;
    }
}
