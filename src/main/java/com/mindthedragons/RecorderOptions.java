package com.mindthedragons;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** The settings of a {@link Recorder}. */
public final class RecorderOptions {
    String key;
    String endpoint;
    List<Map<String, Object>> tools;
    String idSecret;
    boolean neverSendValues;
    boolean neverSendRealIds;
    boolean neverSendAddress;
    Duration timeout;
    HttpClient httpClient;
    Supplier<Instant> now;

    public RecorderOptions() {
    }

    /** The key for this server. With no key the recorder does nothing. */
    public RecorderOptions key(String key) {
        this.key = key;
        return this;
    }

    /** The address records are sent to. With no address the recorder does nothing. */
    public RecorderOptions endpoint(String endpoint) {
        this.endpoint = endpoint;
        return this;
    }

    /** The server's list of tools as JSON text: what it answers to "tools/list", or the list inside it. */
    public RecorderOptions tools(String json) {
        try {
            this.tools = Values.toolsFrom(json);
        } catch (RuntimeException | StackOverflowError problem) {
            this.tools = null;
        }
        return this;
    }

    /** The server's list of tools. Each tool is a map with "name" and "inputSchema", as MCP writes it. */
    public RecorderOptions tools(java.util.Collection<? extends Map<String, ?>> tools) {
        try {
            this.tools = Values.toolsFrom(tools);
        } catch (RuntimeException | StackOverflowError problem) {
            this.tools = null;
        }
        return this;
    }

    /**
     * A secret of your own that IDs are scrambled with. Optional. Without it the server's key is
     * used, and the scrambled IDs start over when that key is replaced.
     */
    public RecorderOptions idSecret(String secret) {
        this.idSecret = secret;
        return this;
    }

    /** Makes sure no value an agent sends and no error message ever leaves this server. */
    public RecorderOptions neverSendValues(boolean never) {
        this.neverSendValues = never;
        return this;
    }

    /** Makes sure no ID ever leaves this server unscrambled. */
    public RecorderOptions neverSendRealIds(boolean never) {
        this.neverSendRealIds = never;
        return this;
    }

    /** Makes sure nothing about where this server is reached is sent. */
    public RecorderOptions neverSendAddress(boolean never) {
        this.neverSendAddress = never;
        return this;
    }

    /** How long one try at sending may take. Default 10 seconds. */
    public RecorderOptions timeout(Duration timeout) {
        this.timeout = timeout;
        return this;
    }

    /** Replaces the client records are sent with. Optional. */
    public RecorderOptions httpClient(HttpClient client) {
        this.httpClient = client;
        return this;
    }
}
