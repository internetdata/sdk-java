package io.internetdata.middleware;

import io.internetdata.Result;
import io.internetdata.model.LookupResponse;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Deciding whether an answer is worth blocking.
 *
 * <p>A condition is written in the shape of a served answer and keyed by the same names the API
 * uses, so what you write here reads like what you get back:
 *
 * <pre>{@code
 * Map.of("location", Map.of("country", List.of("CU", "IR", "KP")))
 * Map.of("asn", Map.of("type", "education"))
 * Map.of("is_vpn", true, "vpn", Map.of("provider", "nordvpn"))
 * Map.of("is_dcproxy", true, "dcproxy", Map.of("hits", Bound.gte(5)))
 * }</pre>
 *
 * <p>A condition on residential proxies or on hosting also refuses people on iCloud Private Relay,
 * Apple's service for iPhone and Mac users, whose addresses are often seen as both. To act on either
 * yet let them in, decide in your own code, on {@code isRelay()} first.
 *
 * <p>A value may be a scalar (a string, compared without regard to case, a number, a boolean or a
 * value the API's models name, such as {@code UserAgentVerdict.VerdictEnum.SPOOFED}), a {@link
 * Collection} meaning any-of, a {@link Bound} comparing a number, or a nested condition. Against a member the
 * answer holds as a list ({@code web}'s rows, {@code pubproxy.protocols}) a value matches when any
 * one element matches it, so {@code Map.of("web", Map.of("port", 443))} needs a row on port 443,
 * and every member of a nested condition has to match that same row. A member set to
 * {@code false} or {@code null} is ignored entirely - a condition states the positive signals you
 * act on, so there is no way to write "block when this is false", which would otherwise read as
 * blocking everybody.
 */
public final class Condition {
    private Condition() {}

    /** Whether an answer satisfies the condition, and should therefore be blocked. */
    public static boolean matches(List<Map<String, Object>> conditions, Result result) {
        Map<String, Object> served = Served.of(result);
        for (Map<String, Object> one : conditions) {
            if (matchesObject(one, served)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The members a condition names that this answer did not carry: a top-level member, or a paid
     * one inside an object every plan gets, by its path ({@code location.city}).
     *
     * <p>A field your plan does not include is absent rather than false, so a condition naming one
     * can never match and the block would silently never fire. An empty object is a real answer,
     * meaning the flag above it is false, so nothing inside one is reported: {@code vpn} present but
     * {@code {}} is not a plan gap. A populated object carries every member the plan includes, so a
     * member missing there is one. A number, a string or a flag holds no members, so a nested
     * condition inside one can never match, and each of its terms is reported by its path too.
     *
     * <p>A bogon's answer reports nothing missing: it is synthesized in the widest shape, so every
     * member is present but a user agent's verdict, which the API answers for a bogon and the client
     * does not, and which no plan gap explains.
     */
    public static List<String> missingMembers(List<Map<String, Object>> conditions, Result result) {
        if (result.isBogon()) {
            return List.of();
        }
        Map<String, Object> served = Served.of(result);
        List<String> missing = new ArrayList<>();
        for (Map<String, Object> one : conditions) {
            for (Map.Entry<String, Object> entry : one.entrySet()) {
                collectMissing(entry.getValue(), served.get(entry.getKey()), entry.getKey(), missing);
            }
        }
        return missing;
    }

    /**
     * Refuse a condition that constrains nothing, holds a {@link Bound} with a NaN limit, writes a
     * bound as a plain map, or holds a value of a type no answer can be compared with, such as an
     * array.
     *
     * <p>Ignoring {@code false} means {@code {"is_vpn": false}} and an empty map have no terms left
     * to satisfy, so they would match every answer and block all traffic. Nobody writes that on
     * purpose, and failing when the middleware is built beats discovering it in production.
     *
     * <p>Every comparison with NaN is false, so a NaN limit made a bound hold for every answer
     * carrying the member, or for none. A map such as {@code {"gte": 5}} reads as a nested condition
     * on a member named {@code gte}, which no answer holds, so it never matched: write it as {@code
     * Bound.gte(5)}. These refusals and a value's name the member's path.
     */
    public static void validate(List<Map<String, Object>> conditions) {
        if (conditions == null) {
            return;
        }
        if (conditions.isEmpty()) {
            throw new IllegalArgumentException(
                    "internetdata: an empty block condition list constrains nothing. "
                            + "Leave blockCondition unset to allow every request.");
        }
        for (Map<String, Object> one : conditions) {
            if (constraintCount(one) == 0) {
                throw new IllegalArgumentException(
                        "internetdata: block condition " + one + " constrains nothing, which would "
                                + "block every request; a member set to false or null is ignored, "
                                + "so state the positive signals you act on");
            }
            refuseUnusable(one, "");
        }
    }

    private static void refuseUnusable(Object condition, String path) {
        if (condition instanceof Bound bound) {
            String side = bound.nanSide();
            if (side != null) {
                throw new IllegalArgumentException(
                        "internetdata: block condition " + path + " has a bound whose " + side
                                + " limit is NaN, which no answer can be compared with");
            }
        } else if (condition instanceof Map<?, ?> map) {
            // The condition itself is at no path, and its keys are members rather than a bound.
            if (!path.isEmpty() && isPlainBound(map)) {
                throw new IllegalArgumentException(
                        "internetdata: block condition " + path + " has a bound written as a plain map, "
                                + map + ", which no answer can match; build it with Bound, as in "
                                + "Bound.gte(5)");
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                refuseUnusable(entry.getValue(), path.isEmpty() ? String.valueOf(entry.getKey())
                        : path + "." + entry.getKey());
            }
        } else if (condition instanceof Collection<?> anyOf) {
            for (Object entry : anyOf) {
                refuseUnusable(entry, path);
            }
        } else if (condition != null && !isComparable(wireValue(condition))) {
            throw new IllegalArgumentException(
                    "internetdata: block condition " + path + " is a " + condition.getClass().getSimpleName()
                            + ", which no answer can match; use a string, a number, a boolean, a Bound, a "
                            + "collection (any of) or a nested map");
        }
    }

    // What an answer can hold, once a generated value is read as its text.
    private static boolean isComparable(Object want) {
        return want instanceof String || want instanceof Boolean
                || want instanceof Number number && !Double.isNaN(number.doubleValue());
    }

    // A value the API's models name, such as VerdictEnum.SPOOFED, is the text the API serves for it.
    private static Object wireValue(Object want) {
        if (want.getClass().getPackageName().equals(LookupResponse.class.getPackageName())
                && Served.value(want) instanceof String text) {
            return text;
        }
        return want;
    }

    // A map of nothing but bound operators names no member any answer holds.
    private static boolean isPlainBound(Map<?, ?> map) {
        return !map.isEmpty() && map.keySet().stream()
                .allMatch(key -> key instanceof String operator && BOUND_KEYS.contains(operator));
    }

    /** How many leaf constraints a condition actually carries. */
    public static int constraintCount(Object condition) {
        if (condition == null || Boolean.FALSE.equals(condition)) {
            return 0;
        }
        if (condition instanceof Bound) {
            return 1;
        }
        if (condition instanceof Map<?, ?> map) {
            int n = 0;
            for (Object value : map.values()) {
                n += constraintCount(value);
            }
            return n;
        }
        if (condition instanceof Collection<?> collection) {
            int n = 0;
            for (Object value : collection) {
                n += constraintCount(value);
            }
            return n;
        }
        return 1;
    }

    // `got` is the answer's member at `path`, null when it did not carry one. Each alternative of an
    // any-of is walked, since any of them may name a member the others do not.
    private static void collectMissing(Object want, Object got, String path, List<String> missing) {
        if (constraintCount(want) == 0) {
            return;
        }
        if (got == null) {
            if (!missing.contains(path)) {
                missing.add(path);
            }
            return;
        }
        if (want instanceof Collection<?> anyOf) {
            for (Object entry : anyOf) {
                collectMissing(entry, got, path, missing);
            }
            return;
        }
        // A served list is never missing, and an object served empty is a real answer.
        if (!(want instanceof Map<?, ?> nested) || got instanceof List<?> || isEmpty(got)) {
            return;
        }
        // A number, a string or a flag holds no members, so every term inside one is missing.
        Map<?, ?> members = got instanceof Map<?, ?> object ? object : Collections.emptyMap();
        for (Map.Entry<?, ?> entry : nested.entrySet()) {
            collectMissing(entry.getValue(), members.get(entry.getKey()), path + "." + entry.getKey(), missing);
        }
    }

    // The generator starts a model's optional list empty, so a detail object served as {} comes
    // back holding one: an object is empty when it holds nothing else.
    private static boolean isEmpty(Object got) {
        return got instanceof Map<?, ?> object && object.values().stream()
                .allMatch(value -> value instanceof Collection<?> list && list.isEmpty());
    }

    private static boolean matchesObject(Map<String, Object> condition, Object value) {
        if (!(value instanceof Map<?, ?> served)) {
            return false;
        }
        for (Map.Entry<String, Object> entry : condition.entrySet()) {
            Object want = entry.getValue();
            if (constraintCount(want) == 0) {
                continue;
            }
            if (!matchesValue(want, served.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether one value satisfies one want.
     *
     * <p>An ABSENT member arrives here as {@code null}, which is exactly what "not in your plan"
     * looks like. Every branch below must therefore reject it, which is what makes an unserved
     * member fail a match rather than pass it.
     */
    private static boolean matchesValue(Object want, Object got) {
        // A list in the answer matches when one of its elements does, so the branches below each
        // compare one element.
        if (got instanceof List<?> elements) {
            for (Object element : elements) {
                if (matchesValue(want, element)) {
                    return true;
                }
            }
            return false;
        }
        if (want instanceof Bound bound) {
            return bound.matches(got);
        }
        if (want instanceof Collection<?> anyOf) {
            for (Object entry : anyOf) {
                // An entry that names nothing is ignored, as such a member is.
                if (constraintCount(entry) > 0 && matchesValue(entry, got)) {
                    return true;
                }
            }
            return false;
        }
        if (want instanceof Map<?, ?> nested) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) nested;
            return matchesObject(typed, got);
        }
        if (want != null && wireValue(want) instanceof String text) {
            // Providers are lowercase slugs and countries uppercase codes on the wire, and a caller
            // should not have to know which, so a string compares without case.
            return got instanceof String other
                    && text.toLowerCase(Locale.ROOT).equals(other.toLowerCase(Locale.ROOT));
        }
        if (want instanceof Number number) {
            return got instanceof Number other
                    && Double.compare(number.doubleValue(), other.doubleValue()) == 0;
        }
        return want.equals(got);
    }

    /** The key set a {@link Bound} is built from, for a caller reading a condition back. */
    public static final Set<String> BOUND_KEYS = Set.of("gte", "gt", "lte", "lt");

    /** A condition as a plain map, for building one from parsed JSON. */
    public static Map<String, Object> of(Map<String, Object> entries) {
        return new LinkedHashMap<>(entries);
    }
}
