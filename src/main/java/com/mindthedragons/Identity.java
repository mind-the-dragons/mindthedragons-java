package com.mindthedragons;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Says who a call is for. The user and the account are the two IDs every screen knows. You can add
 * up to three IDs of your own naming, such as "project". Each ID is scrambled on this server
 * before it is sent.
 *
 * <pre>Identity.user("user-4711").account("acme").with("project", "p-1")</pre>
 */
public final class Identity {
    String user;
    String account;
    Instant userCreated;
    final Map<String, String> other = new LinkedHashMap<>();

    public Identity() {
    }

    /** An identity with the user's ID. */
    public static Identity user(String id) {
        Identity identity = new Identity();
        identity.user = id;
        return identity;
    }

    /** An identity with the account's ID. */
    public static Identity ofAccount(String id) {
        Identity identity = new Identity();
        identity.account = id;
        return identity;
    }

    /** Sets the user's ID. */
    public Identity withUser(String id) {
        this.user = id;
        return this;
    }

    /** Sets the account's ID. */
    public Identity account(String id) {
        this.account = id;
        return this;
    }

    /**
     * When the user's account was created. Optional. It is never sent. This server works out from
     * it whether the account is less than a day old, and sends only that yes or no.
     */
    public Identity userCreated(Instant when) {
        this.userCreated = when;
        return this;
    }

    /** Adds an ID of your own naming, such as "project". */
    public Identity with(String name, String id) {
        if (name != null && id != null) other.put(name, id);
        return this;
    }

    /** Adds what "more" says to what "first" says. "more" wins where both name the same ID. */
    static Identity merged(Identity first, Identity more) {
        if (more == null) return first;
        Identity all = new Identity();
        for (Identity one : new Identity[] {first, more}) {
            if (one == null) continue;
            if (one.user != null && !one.user.isEmpty()) all.user = one.user;
            if (one.account != null && !one.account.isEmpty()) all.account = one.account;
            if (one.userCreated != null) all.userCreated = one.userCreated;
            all.other.putAll(one.other);
        }
        return all;
    }
}
