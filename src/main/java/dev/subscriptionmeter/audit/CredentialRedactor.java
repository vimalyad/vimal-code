package dev.subscriptionmeter.audit;

import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Defense in depth for stored copies only; forwarded traffic is never changed. */
@Component
public class CredentialRedactor {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern SENSITIVE = Pattern.compile("(?i)authorization|cookie|api[-_]?key|password|passwd|secret|access[-_]?token|refresh[-_]?token|id[-_]?token|credential"),
            TOKEN = Pattern.compile("(?i)token");
    private static final Pattern KEYS = Pattern.compile("(?i)(?:(?:cuvk|cudk)_[a-z0-9_-]{43}|sk-ant-[a-z0-9_-]{12,}|sk-(?:proj-|svcacct-)?[a-z0-9_-]{20,}|sm_[a-z0-9_-]{30,}|gh[pousr]_[a-z0-9]{20,}|github_pat_[a-z0-9_]{20,}|AKIA[A-Z0-9]{16}|eyJ[a-z0-9_-]+\\.[a-z0-9_-]+\\.[a-z0-9_-]+)");
    private static final Pattern BEARER = Pattern.compile("(?i)Bearer\\s+[a-z0-9._~+/-]+=*");
    private static final Pattern ASSIGNMENT = Pattern.compile("(?i)((?:api[_-]?key|access[_-]?token|refresh[_-]?token|password|secret)[\\\"']?\\s*[=:]\\s*[\\\"']?)([^\\s\\\"',;}]+)");
    private static final Pattern PRIVATE_KEY_BEGIN = Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----"), PRIVATE_KEY_END = Pattern.compile("-----END [A-Z ]*PRIVATE KEY-----");

    // Captured text is untrusted, so the time to scan it must grow in line with its length whatever it contains. Each rule
    // below notes how it avoids scanning the same characters again from every possible start.

    /** One line containing a sensitive word, or exactly "token". A name with a line break is never sensitive. */
    public boolean sensitive(String key) {
        // Not ".*(word).*": before a line break that rescans the rest of the name for every word in it.
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '\n' || c == '\r' || c == '\u0085' || c == '\u2028' || c == '\u2029') return false;
        }
        return SENSITIVE.matcher(key).find() || TOKEN.matcher(key).matches();
    }
    public String text(String value) {
        if (value == null) return "";
        String result = value.contains("-----BEGIN ") ? privateKeys(value) : value;
        result = replace(result, KEYS, KEY_LETTERS, new KeyStart(), "[REDACTED]", false);
        result = replace(result, BEARER, BEARER_LETTERS, (s, i) -> starts(s, i, 'b', 'e', 'a'), "Bearer [REDACTED]", false);
        return replace(result, ASSIGNMENT, ASSIGNMENT_LETTERS, CredentialRedactor::assignmentStart, "[REDACTED]", true);
    }

    /** From each opening line to the nearest closing line after it. */
    private static String privateKeys(String value) {
        var begin = PRIVATE_KEY_BEGIN.matcher(value);
        var end = PRIVATE_KEY_END.matcher(value);
        StringBuilder out = null;
        int copied = 0;
        while (begin.find(copied)) {
            // With no closing line after this opening one, there is none after a later one either.
            if (!end.find(begin.end())) break;
            if (out == null) out = new StringBuilder(value.length());
            out.append(value, copied, begin.start()).append("[REDACTED PRIVATE KEY]");
            copied = end.end();
        }
        return out == null ? value : out.append(value, copied, value.length()).toString();
    }

    /** First letters of each pattern's alternatives; a table lookup rules out most characters. */
    private static final boolean[] KEY_LETTERS = letters("csgae"), BEARER_LETTERS = letters("b"), ASSIGNMENT_LETTERS = letters("arps");
    private static boolean[] letters(String lower) {
        var table = new boolean[128];
        for (char c : lower.toCharArray()) { table[c] = true; table[Character.toUpperCase(c)] = true; }
        return table;
    }
    private interface Start { boolean at(String value, int index); }

    /**
     * Same result as Pattern.replaceAll, but tries the pattern only where a match can start. Every alternative of these
     * patterns begins with fixed letters, and trying them all at each character of a long conversation dominated the time
     * before a request was sent. A `Start` test may accept too much but must accept every possible beginning: when a
     * pattern gains an alternative, extend its test. `keepName` keeps group 1 in front of the replacement.
     *
     * A failed attempt must also be cheap: it may read a fixed number of characters, or a run that no other start reads
     * (the spaces after "Bearer" or a name). An alternative that can fail after a longer run needs its test to rule that
     * out first, as KeyStart does for eyJ tokens.
     */
    private static String replace(String value, Pattern pattern, boolean[] letters, Start start, String replacement, boolean keepName) {
        var matcher = (java.util.regex.Matcher) null;
        StringBuilder out = null;
        int copied = 0, end = value.length() - 2;
        for (int i = 0; i < end; i++) {
            char c = value.charAt(i);
            if (c > 127 || !letters[c] || !start.at(value, i)) continue;
            if (matcher == null) matcher = pattern.matcher(value);
            if (!matcher.region(i, value.length()).lookingAt()) continue;
            if (out == null) out = new StringBuilder(value.length());
            out.append(value, copied, i);
            if (keepName) out.append(value, matcher.start(1), matcher.end(1));
            out.append(replacement);
            copied = matcher.end();
            i = copied - 1;
        }
        return out == null ? value : out.append(value, copied, value.length()).toString();
    }
    /** ASCII letters in either case, like the patterns' (?i). */
    private static boolean starts(String s, int i, char a, char b, char c) {
        return (s.charAt(i) | 32) == a && (s.charAt(i + 1) | 32) == b && (s.charAt(i + 2) | 32) == c;
    }
    /** Used for one left-to-right scan of one string. */
    private static final class KeyStart implements Start {
        /** End of the last run of token characters examined, and whether a token whose first part is that run is complete. */
        private int runEnd = -1;
        private boolean complete;

        public boolean at(String s, int i) {
            return switch (s.charAt(i) | 32) {
                case 'c' -> starts(s, i, 'c', 'u', 'v') || starts(s, i, 'c', 'u', 'd');
                case 's' -> ((s.charAt(i + 1) | 32) == 'k' && s.charAt(i + 2) == '-') || ((s.charAt(i + 1) | 32) == 'm' && s.charAt(i + 2) == '_');
                case 'g' -> (s.charAt(i + 1) | 32) == 'h' || starts(s, i, 'g', 'i', 't');
                case 'a' -> starts(s, i, 'a', 'k', 'i');
                case 'e' -> starts(s, i, 'e', 'y', 'j') && token(s, i + 3);
                default -> false;
            };
        }
        /**
         * Whether part.part.part follows. Dots end a part, so every eyJ inside one run has the same answer; it is worked
         * out once per run, since a long run can hold many of them.
         */
        private boolean token(String s, int from) {
            if (from > runEnd) {
                runEnd = partEnd(s, from);
                int second = runEnd + 1, secondEnd = runEnd < s.length() && s.charAt(runEnd) == '.' ? partEnd(s, second) : second;
                complete = secondEnd > second && secondEnd < s.length() && s.charAt(secondEnd) == '.' && partEnd(s, secondEnd + 1, secondEnd + 2) > secondEnd + 1;
            }
            return from < runEnd && complete;
        }
        private static int partEnd(String s, int from) { return partEnd(s, from, s.length()); }
        private static int partEnd(String s, int from, int limit) {
            int i = from;
            for (int end = Math.min(limit, s.length()); i < end; i++) {
                char c = s.charAt(i);
                if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-')) break;
            }
            return i;
        }
    }
    private static boolean assignmentStart(String s, int i) {
        return switch (s.charAt(i) | 32) {
            case 'a' -> starts(s, i, 'a', 'p', 'i') || starts(s, i, 'a', 'c', 'c');
            case 'r' -> starts(s, i, 'r', 'e', 'f');
            case 'p' -> starts(s, i, 'p', 'a', 's');
            case 's' -> starts(s, i, 's', 'e', 'c');
            default -> false;
        };
    }
    public String payload(String value) {
        try { return JSON.writeValueAsString(clean(JSON.readTree(value))); }
        catch (RuntimeException e) { return text(value); }
    }
    private Object clean(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (node.isObject()) {
            Map<String,Object> out = new LinkedHashMap<>();
            for (var entry : node.properties()) out.put(text(entry.getKey()), sensitive(entry.getKey()) ? "[REDACTED]" : clean(entry.getValue()));
            return out;
        }
        if (node.isArray()) {
            List<Object> out = new ArrayList<>(); node.forEach(n -> out.add(clean(n))); return out;
        }
        if (node.isString()) return text(node.asString());
        return JSON.readValue(node.toString(), Object.class);
    }
    public String headers(Map<String, List<String>> headers) {
        Map<String, Object> out = new TreeMap<>();
        headers.forEach((name, values) -> {
            // Authentication values are excluded, including custom token/key/cookie headers.
            if (!sensitive(name) && !name.toLowerCase(Locale.ROOT).contains("token"))
                out.put(text(name.toLowerCase(Locale.ROOT)), values.stream().map(this::text).toList());
        });
        return JSON.writeValueAsString(out);
    }
    public String query(String query) {
        if (query == null) return "";
        List<String> pairs = new ArrayList<>();
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            try {
                String key = java.net.URLDecoder.decode(parts[0], java.nio.charset.StandardCharsets.UTF_8);
                String value = parts.length < 2 ? "" : java.net.URLDecoder.decode(parts[1], java.nio.charset.StandardCharsets.UTF_8);
                pairs.add(key + "=" + (sensitive(key) ? "[REDACTED]" : text(value)));
            } catch (IllegalArgumentException e) { pairs.add("[INVALID QUERY ENCODING]"); }
        }
        return String.join("&", pairs);
    }
}
