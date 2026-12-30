// The filters that decide what may leave the customer's server.
//
// They run on the customer's server and are the last thing a value passes before it is sent. The
// ingest service has the same filters, and so has the Hatchling for every other language. All of
// them are checked against the same lists of cases, so they cannot drift apart. A change here
// must be made there too.
//
// The patterns are written so that they mean the same in every language: a digit is 0 to 9, the
// edge of a word is the edge of a run of plain letters, digits and "_", and the end of a text is
// its very end.

package com.mindthedragons;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Filters {
    private Filters() {
    }

    // The names of the inputs that the switches in the Mind the Dragons app add to a tool.
    static final String INTENT_INPUT = "mindthedragons_intent";
    static final String MODEL_INPUT = "mindthedragons_model";
    static final String LIKE_INPUT = "mindthedragons_like";

    // The longest value that is sent, counted in characters.
    static final int MAX_VALUE = 200;

    // The most characters of a value the filter looks at. A longer value is cut first.
    static final int MAX_LOOKED_AT = 500;

    // An input is private when its name contains one of these anywhere ("accessToken", "emailaddress"),
    private static final String[] PRIVATE_PARTS = {
        "password", "passwd", "passphrase", "passcode", "pwd", "pswd", "secret", "token", "apikey", "credential", "cookie", "session",
        "email", "phone", "ssn", "socialsecurity", "cvv", "iban", "jwt", "bearer", "authoriz", "creditcard", "cardnumber", "birth",
        "mnemonic", "recovery", "passport", "taxid", "bankaccount", "accountnumber", "routingnumber", "verificationcode",
        "securitycode", "authcode", "accesscode", "backupcode", "resetcode", "username", "signature", "nonce", "certificate",
        "connectionstring", "databaseurl", "webhook",
    };

    // or when one of its words is one of these ("api_key", "auth"), or when it ends in "key".
    private static final Set<String> PRIVATE_WORDS = new HashSet<>(Arrays.asList(
        "pass", "pw", "key", "keys", "auth", "mail", "card", "pin", "otp", "dob", "seed", "login",
        "sid", "sig", "cc", "pan", "cert", "pem", "dsn"));

    // The edge of a word, where a word is a run of plain letters, digits and "_".
    private static final String B = "(?:(?<![A-Za-z0-9_])(?=[A-Za-z0-9_])|(?<=[A-Za-z0-9_])(?![A-Za-z0-9_]))";

    // In Java "(?i)" on its own only touches plain letters. In the other languages it also covers
    // the few other signs that count as the same letter, and here it does the same.
    private static Pattern rx(String pattern) {
        return Pattern.compile(pattern, Pattern.UNICODE_CASE);
    }

    private static final Pattern CAMEL_EDGE = rx("([a-z0-9])([A-Z])");
    private static final Pattern NOT_WORD_PART = rx("[^a-z0-9]+");
    private static final Pattern NOT_NAME_PART = rx("[^a-z0-9]");
    private static final Pattern MANY_SPACES = rx(" +");

    // A name and password inside an address: "postgres://admin:hunter2@db".
    private static final Pattern ADDRESS_WITH_PASSWORD = rx("(?i)[a-z][a-z0-9+.-]*://[^ /@:]+:[^ /@]+@");
    // "Basic ..." or "Bearer ...", as sent in a sign-in header. The word after it decides.
    private static final Pattern SIGN_IN_HEADER = rx("(?i)" + B + "(basic|bearer) +([^ ]+)");
    // A text that says what a secret is: "password for admin is hunter2", "client_secret: abc123",
    // "api_key=abc123". A "_" before or after the word that names the secret counts as the end of a word.
    private static final Pattern SAYS_SECRET = rx("(?i)(?:password|passwd|passphrase|passcode|pwd|secret|token|apikey|session[_ -]?id|sessid|(?:^|[^A-Za-z0-9])(?:pw|pass|key|sid))(?:[^A-Za-z0-9.!?][^.!?]{0,39}?)??(?:" + B + "is" + B + "|=|:) *([^ ]+)");
    // The same without "is": "my password hunter2".
    private static final Pattern SECRET_THEN_WORD = rx("(?i)(password|passwd|passphrase|passcode|pwd) +([^ ]+)");
    // A one-time code: "otp 483920".
    private static final Pattern ONE_TIME_CODE = rx("(?i)" + B + "(otp|pin) *[:=]? *[0-9]{4,8}" + B);
    // Well-known beginnings of keys.
    private static final Pattern KNOWN_KEY = rx(B + "(sk|pk|rk)[-_][A-Za-z0-9_-]{16,}|" + B + "(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}|" + B + "github_pat_[A-Za-z0-9_]{20,}|" + B + "npm_[A-Za-z0-9]{20,}|" + B + "whsec_[A-Za-z0-9+/=_-]{16,}|" + B + "SG\\.[A-Za-z0-9_-]{16,}\\.[A-Za-z0-9_-]{16,}|" + B + "xox[abprs]-[A-Za-z0-9-]{10,}|" + B + "(AKIA|ASIA)[A-Z0-9]{16}" + B + "|" + B + "AIza[0-9A-Za-z_-]{20,}|" + B + "mtd_[A-Za-z0-9_-]{16,}");
    // A signed token, or any key made of three long parts joined by dots.
    private static final Pattern THREE_PARTS = rx("[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}");
    // A code in groups of four to six capitals and digits joined by dashes, as recovery codes and licence keys are written.
    private static final Pattern GROUPED_CODE = rx("^[A-Z0-9]{4,6}(-[A-Z0-9]{4,6}){2,}\\z");
    private static final Pattern EMAIL_IN_TEXT = rx("(?i)[^ @<>\"'(),;:]+(@|%40)[^ @<>\"'(),;:]+");
    private static final Pattern SOCIAL_SEC = rx(B + "[0-9]{3}[- ][0-9]{2}[- ][0-9]{4}" + B);
    // A phone number or a card number: ten or more digits, with or without separators.
    private static final Pattern LONG_NUMBER = rx("\\+?[0-9][0-9 ()._/-]{8,}[0-9]");
    private static final Pattern DATE_IN_TEXT = rx("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Pattern NET_ADDRESS = rx("^[0-9]{1,3}(\\.[0-9]{1,3}){3}\\z");
    // A link: its beginning ("https://", or "www." when it has none), then everything up to the next
    // space. The beginning is at most 32 characters.
    private static final Pattern LINK_IN_TEXT = rx("(?i)(?:[a-z][a-z0-9+.-]{0,31}://|www\\.)[^ ]*");
    // The beginning of a link that has one.
    private static final Pattern LINK_BEGINNING = rx("(?i)^[a-z][a-z0-9+.-]{0,31}://");
    // One unbroken piece of letters and digits this long, in the path of a link, is taken for a key.
    private static final Pattern LONG_PATH_PIECE = rx("[A-Za-z0-9]{20,}");
    // A word given with "=" to a name that says it is secret: "password=hunter", "api_key=abc", "sid=abc".
    private static final Pattern GIVEN_SECRET = rx("(?i)(password|passwd|passphrase|passcode|pwd|secret|token|apikey|session[_-]?id|sessid|(?:^|[^A-Za-z0-9])(?:pw|pass|key|sid|auth|sig|signature|cookie))=[^ ]+");
    // An ordinary word: small letters, with or without one capital in front, or capitals only. A
    // character that is not plain ASCII counts as a small letter. A sign-in after "Basic" never looks like this.
    private static final Pattern ORDINARY_WORD = rx("^(?:[A-Z]?[a-z\\u0080-\\uFFFF]+|[A-Z]+)\\z");
    private static final Pattern THE_WORD_TOKEN = rx("(?i)^tokens?\\z");

    private static final Pattern HAS_DIGIT = rx("[0-9]");
    private static final Pattern HAS_CAPITAL = rx("[A-Z]");
    private static final Pattern HAS_SMALL = rx("[a-z]");
    private static final Pattern NOT_LETTER = rx("[^A-Za-z]");
    private static final Pattern ONLY_KEY_LETTERS = rx("^[A-Za-z0-9+/=_-]+\\z");
    private static final Pattern NOT_LETTER_DIGIT = rx("[^A-Za-z0-9]+");
    private static final Pattern TRAILING_SIGNS = rx("[.,;!?\"')\\]]+\\z");
    private static final Pattern AROUND_SIGNS = rx("^[\"'(\\[{<]+|[\"')\\]}>.,;:!?]+\\z");

    // ---- Text, counted the same way in every language ----

    /** Says whether a text is whole: it holds no half of a character that takes two. */
    static boolean isWhole(String text) {
        for (int at = 0; at < text.length(); at++) {
            char sign = text.charAt(at);
            if (Character.isHighSurrogate(sign)) {
                if (at + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(at + 1))) return false;
                at++;
            } else if (Character.isLowSurrogate(sign)) return false;
        }
        return true;
    }

    /** How many characters a text has, where a character that takes two counts once. */
    static int characters(String text) {
        int count = 0;
        for (int at = 0; at < text.length(); at++) {
            if (Character.isHighSurrogate(text.charAt(at)) && at + 1 < text.length() && Character.isLowSurrogate(text.charAt(at + 1))) at++;
            count++;
        }
        return count;
    }

    /** The first characters of a text, never cutting a character that takes two in half. */
    static String cutCharacters(String text, int most) {
        if (text.length() <= most) return text;
        int count = 0;
        for (int at = 0; at < text.length(); at++) {
            if (count == most) return text.substring(0, at);
            if (Character.isHighSurrogate(text.charAt(at)) && at + 1 < text.length() && Character.isLowSurrogate(text.charAt(at + 1))) at++;
            count++;
        }
        return text;
    }

    private static int digits(String text) {
        int count = 0;
        for (int at = 0; at < text.length(); at++) {
            char sign = text.charAt(at);
            if (sign >= '0' && sign <= '9') count++;
        }
        return count;
    }

    // Small letters the way every language here makes them: only plain capitals change.
    static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }

    // Splits a text the way the other languages do: an empty piece at either end is kept.
    private static String[] split(Pattern pattern, String text) {
        return pattern.split(text, -1);
    }

    private static String[] split(String text, char sign) {
        return text.split(Pattern.quote(String.valueOf(sign)), -1);
    }

    private static String replace(Pattern pattern, String text, Function<MatchResult, String> with) {
        Matcher found = pattern.matcher(text);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (found.find()) {
            out.append(text, last, found.start());
            out.append(with.apply(found.toMatchResult()));
            last = found.end();
        }
        out.append(text, last, text.length());
        return out.toString();
    }

    /** Says whether an input's name says that it holds something private. The value of such an input is never sent. */
    static boolean privateName(String name) {
        String flat = NOT_NAME_PART.matcher(lower(name)).replaceAll("");
        if (flat.endsWith("key")) return true;
        for (String part : PRIVATE_PARTS) if (flat.contains(part)) return true;
        for (String word : split(NOT_WORD_PART, lower(CAMEL_EDGE.matcher(name).replaceAll("$1 $2")))) if (PRIVATE_WORDS.contains(word)) return true;
        return false;
    }

    // Says whether a character is a control character or any kind of space. Each run of them
    // becomes one plain space, so the patterns only ever meet " ".
    private static boolean spaceLike(char sign) {
        return sign <= 0x20 || (sign >= 0x7f && sign <= 0xa0) || sign == 0x1680 || (sign >= 0x2000 && sign <= 0x200b)
            || sign == 0x2028 || sign == 0x2029 || sign == 0x202f || sign == 0x205f || sign == 0x3000 || sign == 0xfeff;
    }

    private static boolean isWordPart(char sign) {
        return sign == '_' || (sign >= '0' && sign <= '9') || (sign >= 'A' && sign <= 'Z') || (sign >= 'a' && sign <= 'z');
    }

    // Says whether a word looks like a password or a key: five characters or more, with a digit or a sign in it.
    private static boolean looksSecret(String word) {
        String bare = TRAILING_SIGNS.matcher(word).replaceAll("");
        return characters(bare) >= 5 && NOT_LETTER.matcher(bare).find();
    }

    // Says whether any match of a pattern ends in a word that looks like a password or a key.
    private static boolean endsInSecret(String text, Pattern pattern) {
        Matcher found = pattern.matcher(text);
        while (found.find()) {
            String last = found.group(found.groupCount());
            if (last != null && looksSecret(last)) return true;
        }
        return false;
    }

    // Says whether one word of the text, with no spaces in it, looks like a key.
    private static boolean looksLikeKey(String word) {
        String bare = AROUND_SIGNS.matcher(word).replaceAll("");
        // A link is not a key. What could hold a key was taken out of it before.
        if (bare.contains("://") || bare.startsWith("www.")) return false;
        return keyShaped(bare);
    }

    // Says whether a word, with the signs around it taken off, is shaped like a key.
    private static boolean keyShaped(String bare) {
        if (GROUPED_CODE.matcher(bare).find() && HAS_DIGIT.matcher(bare).find()) return true;
        // The whole word: long, made only of what keys are made of, with capitals, small letters and digits.
        if (bare.length() >= 20 && ONLY_KEY_LETTERS.matcher(bare).find() && HAS_CAPITAL.matcher(bare).find() && HAS_SMALL.matcher(bare).find() && HAS_DIGIT.matcher(bare).find()) return true;
        // Its unbroken parts: a long part that mixes letters and digits, or capitals and small letters
        // with no pattern to them, or that is very long.
        for (String part : split(NOT_LETTER_DIGIT, bare)) {
            if (part.length() < 16) continue;
            int capitals = 0;
            int small = 0;
            for (int at = 0; at < part.length(); at++) {
                char sign = part.charAt(at);
                if (sign >= 'A' && sign <= 'Z') capitals++;
                else if (sign >= 'a' && sign <= 'z') small++;
            }
            int digits = digits(part);
            if ((digits > 0 && capitals + small > 0) || (capitals >= 3 && small >= 3) || part.length() >= 32) return true;
        }
        return false;
    }

    // What is written in the place of a secret that was taken out of a text.
    private static final String LEFT_OUT = "\u2026";

    // What is kept of a link: its beginning, the name of its site and the plain parts of its path.
    // What stands after the first "?" or "#" is left out. So is a name in front of the site's name
    // ("name@site"). A part of the path that is shaped like a key, or that holds 20 or more letters
    // and digits in one piece, is replaced by "…".
    private static String cleanLink(String link) {
        Matcher start = LINK_BEGINNING.matcher(link);
        String beginning = start.find() ? start.group() : "";
        String rest = link.substring(beginning.length());
        int cut = -1;
        for (int at = 0; at < rest.length(); at++) {
            if (rest.charAt(at) == '?' || rest.charAt(at) == '#') {
                cut = at;
                break;
            }
        }
        if (cut >= 0) rest = rest.substring(0, cut);
        String[] parts = split(rest, '/');
        String site = parts[0];
        StringBuilder text = new StringBuilder(beginning);
        text.append(site.substring(site.lastIndexOf('@') + 1));
        for (int at = 1; at < parts.length; at++) {
            text.append('/');
            text.append(keyShaped(parts[at]) || LONG_PATH_PIECE.matcher(parts[at]).find() ? LEFT_OUT : parts[at]);
        }
        return text.toString();
    }

    // Leaves out the word after "Basic" or "Bearer" unless it is an ordinary word and not a sign-in.
    // After "Basic" a word is ordinary when it is shaped like one ("Basic auth", "basic information").
    // After "Bearer" only the word "token" is, because a token can be shaped like any word.
    private static String withoutSignIn(String text) {
        StringBuilder result = new StringBuilder();
        int last = 0;
        Matcher found = SIGN_IN_HEADER.matcher(text);
        while (found.find()) {
            String word = AROUND_SIGNS.matcher(found.group(2)).replaceAll("");
            boolean ordinary = found.group(1).equalsIgnoreCase("basic") ? ORDINARY_WORD.matcher(word).find() : THE_WORD_TOKEN.matcher(word).find();
            if (ordinary) continue;
            result.append(text, last, found.start(2));
            result.append(LEFT_OUT);
            last = found.end(2);
        }
        result.append(text, last, text.length());
        return result.toString();
    }

    // Writes signs the way they are read, before the rules look at a text: signs that nobody sees
    // are left out, full-width letters and digits and the digits of Arabic become the ordinary
    // ones, and every kind of dash becomes "-".
    private static String plainSigns(String text, boolean spaces) {
        StringBuilder out = new StringBuilder(text.length());
        for (int at = 0; at < text.length(); at++) {
            char sign = text.charAt(at);
            if (sign == 0xAD || sign == 0x200B || sign == 0x2060 || sign == 0xFEFF) continue;
            if (sign >= 0xFF01 && sign <= 0xFF5E) out.append((char) (sign - 0xFEE0));
            else if (sign >= 0x0660 && sign <= 0x0669) out.append((char) (sign - 0x0660 + '0'));
            else if (sign >= 0x06F0 && sign <= 0x06F9) out.append((char) (sign - 0x06F0 + '0'));
            else if ((sign >= 0x2010 && sign <= 0x2015) || sign == 0x2212) out.append('-');
            else out.append(spaces && spaceLike(sign) ? ' ' : sign);
        }
        return out.toString();
    }

    // The same for the name of a model: full-width signs and dashes, or every kind of space.
    private static String plain(String text, boolean spaces, boolean dashes) {
        char[] signs = text.toCharArray();
        for (int at = 0; at < signs.length; at++) {
            char sign = signs[at];
            if (sign >= 0xFF01 && sign <= 0xFF5E) signs[at] = (char) (sign - 0xFEE0);
            else if (dashes && ((sign >= 0x2010 && sign <= 0x2015) || sign == 0x2212)) signs[at] = '-';
            else if (spaces && spaceLike(sign)) signs[at] = ' ';
        }
        return new String(signs);
    }

    private static String trimSpaces(String text) {
        int from = 0;
        int to = text.length();
        while (from < to && text.charAt(from) == ' ') from++;
        while (to > from && text.charAt(to - 1) == ' ') to--;
        return text.substring(from, to);
    }

    /**
     * Makes a value safe to send. It returns "" when the value must not be sent. Known limit: it
     * cannot recognise every secret, for example a short key with no name next to it, a short key in
     * the path of a link, or a password typed as plain words into an input with an ordinary name.
     */
    static String safeValue(String name, String value) {
        if (privateName(name) || !isWhole(value)) return "";
        String text = trimSpaces(MANY_SPACES.matcher(plainSigns(cutCharacters(value, MAX_LOOKED_AT), true)).replaceAll(" "));
        if (text.isEmpty()) return "";
        if (ADDRESS_WITH_PASSWORD.matcher(text).find()) return "";
        // Every link is cut down to what cannot hold a secret. The rules below see only what is left of it.
        text = replace(LINK_IN_TEXT, text, found -> cleanLink(found.group()));
        if (ONE_TIME_CODE.matcher(text).find() || KNOWN_KEY.matcher(text).find()) return "";
        if (endsInSecret(text, SIGN_IN_HEADER) || endsInSecret(text, SAYS_SECRET) || endsInSecret(text, SECRET_THEN_WORD)) return "";
        Matcher three = THREE_PARTS.matcher(text);
        while (three.find()) if (HAS_DIGIT.matcher(three.group()).find()) return "";
        for (String word : split(text, ' ')) if (looksLikeKey(word)) return "";

        // What passed the rules above can still be a sign-in made of plain letters. The word after
        // "Basic" or "Bearer" is left out unless it is an ordinary word, and so is a word given with "=".
        text = replace(GIVEN_SECRET, withoutSignIn(text), found -> found.group(1) + "=" + LEFT_OUT);
        text = BANK_ACCOUNT.matcher(text).replaceAll("[number]");
        text = SOCIAL_SEC.matcher(EMAIL_IN_TEXT.matcher(text).replaceAll("[email]")).replaceAll("[number]");
        StringBuilder result = new StringBuilder();
        int last = 0;
        Matcher found = LONG_NUMBER.matcher(text);
        while (found.find()) {
            int end = found.end();
            result.append(text, last, found.start());
            last = end;
            String number = found.group();
            // Part of a longer word, such as an id: leave it. A date or a network address: leave it.
            boolean inWord = (found.start() > 0 && isWordPart(text.charAt(found.start() - 1))) || (end < text.length() && isWordPart(text.charAt(end)));
            result.append(!inWord && !DATE_IN_TEXT.matcher(number).find() && !NET_ADDRESS.matcher(number).find() && digits(number) >= 10 ? "[number]" : number);
        }
        result.append(text, last, text.length());
        text = result.toString();
        if (characters(text) > MAX_VALUE) text = cutCharacters(text, MAX_VALUE - 1) + "\u2026";
        return text;
    }

    // Signs that turn the direction of the text around them. They can make a text read as something else.
    private static final Pattern DIRECTION_MARKS = rx("[\\u202a-\\u202e\\u2066-\\u2069]");
    // A link with something after the name of its site. What comes after can hold a key or a token.
    private static final Pattern LINK_WITH_PATH = rx("(?i)" + B + "([a-z][a-z0-9+.-]*://[^ /?#]+)[/?#][^ ]*");
    // A word that names a secret, followed by a word with a digit in it: "token abcd1234efgh",
    // "api_key":"abcd1234", "session_id=abcd1234". A "_" before a word that names a key counts as
    // the start of a word. Not before "code", so that "error_code 12345" stays.
    private static final Pattern NAMED_SECRET = rx("(?i)(?:(?:^|[^A-Za-z0-9])(?:token|secret|key|sid|session[_ -]?id|sessid)|" + B + "(?:code|pin|otp))(?:[ :=#\"'_-]+|" + B + ")([^ ]*)");
    // A text that speaks of signing in: "login failed", "wrong credentials", "authentication", "password".
    private static final Pattern SPEAKS_OF_SIGN_IN = rx("(?i)(?:^|[^A-Za-z])(?:log[ -]?[io]n|sign[ -]?in)|credential|creds|auth|passw|pwd");
    // A word made of two parts joined by one ":" or "/", as a name and its password are written: "admin:hunter2".
    private static final Pattern NAME_AND_SECRET = rx("^[^:/]+[:/]([^:/]+)\\z");
    // A bank account number as it is written across borders (IBAN): two letters, two digits, then groups of four.
    private static final Pattern BANK_ACCOUNT = rx(B + "[A-Z]{2}[0-9]{2}(?: ?[A-Z0-9]{4}){2,7}(?: ?[A-Z0-9]{1,3})?" + B);

    // Says whether a word, with the signs after it taken off, has five or more characters and a digit in it.
    private static boolean hasDigitAndLength(String word) {
        String bare = TRAILING_SIGNS.matcher(word).replaceAll("");
        return characters(bare) >= 5 && HAS_DIGIT.matcher(bare).find();
    }

    /**
     * Makes an agent's reason for a call safe to send. It returns "" when the reason must not be
     * sent. A link keeps only the name of its site. A sentence that names a secret and then gives a
     * word with a digit in it is not sent. Neither is a text that speaks of signing in and holds a
     * name and a password as one word ("admin:hunter2", "admin/hunter2"), where the second part has
     * a digit in it. A bank account number is replaced by a marker. Then the reason goes through
     * safeValue. Known limit: it cannot recognise a person's name, a street address or a date of birth.
     */
    static String safeReason(String reason) {
        if (!isWhole(reason)) return "";
        String text = DIRECTION_MARKS.matcher(plainSigns(cutCharacters(reason, MAX_LOOKED_AT), false)).replaceAll("");
        text = trimSpaces(MANY_SPACES.matcher(plainSigns(text, true)).replaceAll(" "));
        Matcher named = NAMED_SECRET.matcher(text);
        while (named.find()) if (hasDigitAndLength(named.group(1))) return "";
        text = BANK_ACCOUNT.matcher(replace(LINK_WITH_PATH, text, found -> found.group(1) + "/" + LEFT_OUT)).replaceAll("[number]");
        if (SPEAKS_OF_SIGN_IN.matcher(text).find()) {
            for (String word : split(text, ' ')) {
                Matcher found = NAME_AND_SECRET.matcher(word);
                if (found.find() && hasDigitAndLength(found.group(1))) return "";
            }
        }
        return safeValue(INTENT_INPUT, text);
    }

    // The most characters the name of a model may have, and the most words.
    private static final int MAX_MODEL_NAME = 64;
    private static final int MAX_MODEL_WORDS = 4;

    // What the name of a model is made of: letters, digits, spaces and a few signs. No "@", so never an email address.
    private static final Pattern MODEL_NAME_PATTERN = rx("^[A-Za-z0-9][A-Za-z0-9 ._:/()-]*\\z");
    // A date as model versions are written: "20250929" or "2024-08-06". Only a real month and day, in this century.
    private static final Pattern MODEL_DATE = rx(B + "20[0-9]{2}-?(0[1-9]|1[0-2])-?(0[1-9]|[12][0-9]|3[01])" + B);
    // What may stand between two groups of digits of one number.
    private static final Pattern NUMBER_GOES_ON = rx("^[ ._:/()-]*[0-9]");
    // Digits with nothing but signs and spaces between them: one number, however it is written.
    private static final Pattern DIGIT_RUN = rx("[0-9][0-9 ._:/()-]*");
    // The name of a site followed by a path or a port: "example.com/reset", "db.example.com:5432".
    private static final Pattern SITE_WITH_PATH = rx("[A-Za-z]\\.[A-Za-z]{2,}(/|:[0-9])");
    // A word that names a secret, then a word with a digit in it: "token abcd1234".
    private static final Pattern SECRET_WORD = rx("(?i)" + B + "(token|secret|key|passcode|pass|pw|pin|otp)" + B + "[ :=#]+[^ ]*[0-9]");
    // An unbroken piece of letters and digits this long. With both in it, it is a key or a fingerprint, not part of a name.
    private static final Pattern LONG_PIECE = rx("[A-Za-z0-9]{16,}");
    private static final Pattern HAS_LETTER = rx("[A-Za-z]");
    // What agents write when they do not know. None of it is the name of a model.
    private static final Set<String> NOT_A_MODEL = new HashSet<>(Arrays.asList(
        "unknown", "none", "null", "undefined", "n/a", "na", "not sure", "unsure",
        "ai", "an ai", "assistant", "ai assistant", "an ai assistant",
        "llm", "language model", "large language model", "a large language model"));

    /**
     * Reads what an agent wrote as the name of its AI model. It returns the name in small letters,
     * or "" when the text is not shaped like the name of a model:
     *   - 64 characters and four words at most, made of letters, digits, spaces and . _ : / ( ) -
     *   - It has a letter in it. It has no "@", no "//" and no ":/", and no path or port after the name of a site.
     *   - It is not one of the ways to say "I do not know".
     *   - One date, as model versions carry it, is set aside. What is left has no number of nine
     *     digits or more, however it is written, and fewer than thirteen digits in all.
     *   - What is left passes the filter for secrets (safeValue) unchanged, and no word that names a
     *     secret is followed by a word with a digit in it. No unbroken piece of 16 letters and
     *     digits has both in it.
     * Known limits: a short text that is not the name of a model passes, such as a person's name or
     * a few plain words. So does a number of fewer than nine digits. A name written with capitals,
     * small letters and digits in one unbroken piece of 20 characters or more is taken for a key.
     */
    static String safeModel(String given) {
        if (!isWhole(given)) return "";
        String text = trimSpaces(MANY_SPACES.matcher(plain(plain(cutCharacters(given, MAX_LOOKED_AT), false, true), true, false)).replaceAll(" "));
        if (text.isEmpty() || Json.utf8Length(text) > MAX_MODEL_NAME || !MODEL_NAME_PATTERN.matcher(text).find() || !HAS_LETTER.matcher(text).find()) return "";
        if (text.contains("//") || text.contains(":/") || split(text, ' ').length > MAX_MODEL_WORDS) return "";
        if (SITE_WITH_PATH.matcher(text).find() || SECRET_WORD.matcher(text).find() || NOT_A_MODEL.contains(lower(text))) return "";
        // One date is set aside, unless more digits follow it: then it is part of a longer number.
        String rest = text;
        Matcher date = MODEL_DATE.matcher(text);
        if (date.find() && !NUMBER_GOES_ON.matcher(text.substring(date.end())).find()) rest = text.substring(0, date.start()) + "x" + text.substring(date.end());
        if (digits(rest) >= 13) return "";
        Matcher run = DIGIT_RUN.matcher(rest);
        while (run.find()) if (digits(run.group()) >= 9) return "";
        Matcher piece = LONG_PIECE.matcher(rest);
        while (piece.find()) if (HAS_DIGIT.matcher(piece.group()).find() && HAS_LETTER.matcher(piece.group()).find()) return "";
        if (!safeValue(MODEL_INPUT, rest).equals(rest)) return "";
        return lower(text);
    }

    static final Pattern ID_NAME_PATTERN = rx("^[A-Za-z][A-Za-z0-9_]{0,31}\\z");
    private static final Pattern PLAIN_ID_PATTERN = rx("^[A-Za-z0-9][A-Za-z0-9_.:|-]{0,127}\\z");
    // A key with a well-known beginning, at the start of an ID or after a sign: "live_sk_...".
    private static final Pattern KEY_IN_ID = rx("(^|[^A-Za-z0-9])((sk|pk|rk)[-_][A-Za-z0-9_-]{16,}|glpat-[A-Za-z0-9_-]{16,}|ya29[.][A-Za-z0-9_-]{16,})");
    // A United States social security number, as it is written.
    private static final Pattern SOCIAL_SECURITY_ID = rx("^[0-9]{3}-[0-9]{2}-[0-9]{4}\\z");

    /**
     * Says whether a name is one under which a server's code says when the user's account was
     * created: "userCreated", and the ways it is easily written differently, such as "user_created"
     * or "userCreatedAt". What is given under such a name is a date and not an ID.
     */
    static boolean saysWhenCreated(String name) {
        String plain = lower(name.replace("_", "").replace("-", ""));
        return plain.equals("usercreated") || plain.equals("usercreatedat");
    }

    /**
     * Says whether an ID may be sent as it is: letters, digits and the signs _ . : | -, 128
     * characters at most, and not a key with a well-known beginning, a signed token or a social
     * security number. An email address is not a plain ID.
     * Known limit: a key made of random letters and digits looks the same as an ID made of random
     * letters and digits, and passes. So does a number that is a phone number or a card number.
     */
    static boolean plainId(String value) {
        if (!PLAIN_ID_PATTERN.matcher(value).find() || KNOWN_KEY.matcher(value).find() || KEY_IN_ID.matcher(value).find() || SOCIAL_SECURITY_ID.matcher(value).find()) return false;
        Matcher found = THREE_PARTS.matcher(value);
        while (found.find()) if (HAS_DIGIT.matcher(found.group()).find()) return false;
        return true;
    }

    // The ends of names that are kept for private networks, test setups and one's own computer.
    private static final String[] PRIVATE_ENDINGS = {".localhost", ".local", ".localdomain", ".internal", ".intranet", ".intra", ".private", ".priv", ".lan", ".home", ".corp", ".arpa", ".svc", ".cluster", ".default", ".consul", ".box", ".ts.net", ".onion", ".dmz", ".vpc", ".test", ".example", ".invalid"};

    // The last part of a public name is a plain ending such as "com", never a number.
    private static final Pattern NAME_ENDING = rx("^([a-z]{2,24}|xn--[a-z0-9-]{1,59})\\z");
    private static final Pattern NAME_PART = rx("^[a-z0-9-]{1,24}\\z");
    private static final Pattern ONLY_DIGITS = rx("^[0-9]+\\z");

    private static boolean isHex(char sign) {
        return (sign >= '0' && sign <= '9') || (sign >= 'a' && sign <= 'f') || (sign >= 'A' && sign <= 'F');
    }

    private static boolean escapesAreWhole(String text) {
        for (int at = 0; at < text.length(); at++) {
            if (text.charAt(at) != '%') continue;
            if (at + 2 >= text.length() || !isHex(text.charAt(at + 1)) || !isHex(text.charAt(at + 2))) return false;
        }
        return true;
    }

    /**
     * Turns the address a server was reached at into the form that may be sent, or "" when nothing
     * may: "https://", the server's public name, a port of its own, and "/". The path, the query
     * and any sign-in are dropped; a request over plain http, a number address, a private name and
     * a name with a part that could be an ID give nothing.
     */
    static String publicAddress(String seen) {
        if (seen == null || seen.isEmpty() || seen.length() > 2000) return "";
        for (int at = 0; at < seen.length(); at++) {
            char sign = seen.charAt(at);
            if (sign < 0x20 || sign == 0x7f) return "";
        }
        String start = "https://";
        if (!seen.regionMatches(true, 0, start, 0, start.length())) return "";
        String rest = seen.substring(start.length());
        int fragment = rest.indexOf('#');
        if (fragment >= 0) {
            if (!escapesAreWhole(rest.substring(fragment + 1))) return "";
            rest = rest.substring(0, fragment);
        }
        int query = rest.indexOf('?');
        if (query >= 0) rest = rest.substring(0, query);
        int slash = rest.indexOf('/');
        String site = slash >= 0 ? rest.substring(0, slash) : rest;
        if (slash >= 0 && !escapesAreWhole(rest.substring(slash))) return "";
        // A sign-in in front of the name is dropped.
        site = site.substring(site.lastIndexOf('@') + 1);
        String host = site;
        String port = "";
        int colon = site.lastIndexOf(':');
        if (colon >= 0 && !site.endsWith("]")) {
            host = site.substring(0, colon);
            port = site.substring(colon + 1);
            if (!port.isEmpty() && !ONLY_DIGITS.matcher(port).find()) return "";
        }
        host = lower(host);
        if (host.length() > 253) return "";
        for (String ending : PRIVATE_ENDINGS) if (host.endsWith(ending)) return "";
        String[] parts = split(host, '.');
        if (parts.length < 2 || !NAME_ENDING.matcher(parts[parts.length - 1]).find()) return "";
        for (String part : parts) if (!NAME_PART.matcher(part).find() || digits(part) > 2) return "";
        String own = "";
        if (!port.isEmpty()) {
            if (port.length() > 5) return "";
            int number = Integer.parseInt(port);
            if (number < 1 || number > 65535) return "";
            if (number != 443) own = ":" + number;
        }
        return "https://" + host + own + "/";
    }
}
