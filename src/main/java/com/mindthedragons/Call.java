package com.mindthedragons;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What a server's own code tells a {@link Recorder} about one finished tool call.
 *
 * <pre>recorder.record(Call.of("list_sightings", Outcome.SUCCESS).duration(Duration.ofMillis(12)));</pre>
 */
public final class Call {
    final String tool;
    final String outcome;
    String failureKind;
    List<InvalidInput> invalidInputs;
    Map<String, ?> inputs;
    Identity identity;
    Duration duration;
    Instant time;
    String client;
    String userAgent;

    private Call(String tool, String outcome) {
        this.tool = tool;
        this.outcome = outcome;
    }

    /** A call to a tool, by the tool's name, and how it ended: one of the texts in {@link Outcome}. */
    public static Call of(String tool, String outcome) {
        return new Call(tool, outcome);
    }

    /**
     * Says more about a call that did not work: "validation", "permission", "timeout",
     * "rate_limited", "upstream_4xx", "upstream_5xx", "cancelled" or "internal". Optional.
     */
    public Call failureKind(String kind) {
        this.failureKind = kind;
        return this;
    }

    /** For a rejected call: an input that was not valid, and why. A name outside the tool's definition is counted, not sent. */
    public Call invalidInput(String name, String reason) {
        if (invalidInputs == null) invalidInputs = new ArrayList<>();
        invalidInputs.add(new InvalidInput(name, reason));
        return this;
    }

    /**
     * What the agent sent, by name. Optional. It stays in memory on this server. A value is sent
     * only for an input the customer turned on in the Mind the Dragons app, after the filter for secrets.
     */
    public Call inputs(Map<String, ?> inputs) {
        this.inputs = inputs;
        return this;
    }

    /** Who the call is for. Optional. */
    public Call identity(Identity identity) {
        this.identity = identity;
        return this;
    }

    /** How long the call took. */
    public Call duration(Duration duration) {
        this.duration = duration;
        return this;
    }

    /** When the call happened. Default: now. */
    public Call time(Instant time) {
        this.time = time;
        return this;
    }

    /** The name the AI app gives for itself. Optional. */
    public Call client(String name) {
        this.client = name;
        return this;
    }

    /** The request's User-Agent header. Optional. */
    public Call userAgent(String userAgent) {
        this.userAgent = userAgent;
        return this;
    }
}
