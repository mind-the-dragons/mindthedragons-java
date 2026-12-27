package com.mindthedragons;

/**
 * One input of a rejected call that was not valid, and why. The reason is one of "missing",
 * "wrong_type", "not_allowed_value", "wrong_format", "out_of_range" and "other".
 */
public final class InvalidInput {
    private final String name;
    private final String reason;

    public InvalidInput(String name, String reason) {
        this.name = name;
        this.reason = reason == null ? "other" : reason;
    }

    public String name() {
        return name;
    }

    public String reason() {
        return reason;
    }
}
