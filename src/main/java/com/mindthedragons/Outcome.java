package com.mindthedragons;

/** How a call ended. */
public final class Outcome {
    private Outcome() {
    }

    public static final String SUCCESS = "success";
    public static final String PENDING = "pending";
    public static final String INPUT_REQUIRED = "input_required";
    public static final String INVALID_ARGUMENTS = "invalid_arguments";
    public static final String ERROR = "error";
    public static final String TIMEOUT = "timeout";
    public static final String CANCELLED = "cancelled";
    public static final String UNKNOWN = "unknown";
}
