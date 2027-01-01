package io.internetdata.middleware;

import io.internetdata.Bogon;
import io.internetdata.ErrorKind;
import io.internetdata.LookupOptions;
import io.internetdata.Result;
import io.internetdata.InternetData;
import io.internetdata.InternetDataException;
import io.internetdata.model.UserAgentVerdict;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * The framework-agnostic half of a web middleware: resolve a client address, classify it, and
 * decide whether the condition matched.
 *
 * <p>An adapter - the Spring Boot starter - keeps only the parts that are genuinely
 * framework-shaped and shares everything here, so the shared conformance corpus is asserted once
 * for Java rather than once per framework.
 */
public final class Core<R> {
    /** The most crawler agents one address is looked up with while it is remembered. */
    public static final int MAX_AGENTS_PER_ADDRESS = 4;

    private static final System.Logger LOG = System.getLogger("io.internetdata");
    // What the warning about a non-public client address is remembered as.
    private static final String NOT_PUBLIC = "not-public";
    // Longer than any address in brackets with its zone and port.
    private static final int LONGEST_WITH_PORT = 128;
    private static final Pattern DOTTED_QUAD = Pattern.compile("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
    private static final Pattern PORT = Pattern.compile(":[0-9]{1,5}");
    // The most often a kind of failed lookup is logged: a site whose lookups fail sees every request
    // fail the same way, and one line a request would be an outage of its own.
    private static final long FAILURE_LOG_EVERY = Duration.ofMinutes(1).toNanos();
    private static final String NO_KEY = "internetdata: no API key is set, so addresses are looked up on "
            + "the small quota this server's own address has, with the basic fields alone. Pass apiKey, "
            + "or a client of your own: https://app.internetdata.io";

    private final Options<R> options;
    private final InternetData client;
    private final LookupOptions lookupOptions;
    private final Function<R, String> selector;
    private final Function<R, String> userAgentOf;
    private final CrawlerAgents agents;
    private final List<Map<String, Object>> condition;
    private final Set<String> warned = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final LongSupplier nanos;
    // When each kind of failed lookup was last logged, on nanos; null before the first. A spent
    // quota, a refused key and a failure that passes keep a minute each.
    private final AtomicReference<Long> cappedLoggedAt = new AtomicReference<>();
    private final AtomicReference<Long> refusedKeyLoggedAt = new AtomicReference<>();
    private final AtomicReference<Long> passingLoggedAt = new AtomicReference<>();

    /**
     * @param defaultIpSelector the framework's own accessor, used when the caller named none.
     */
    public Core(Options<R> options, Function<R, String> defaultIpSelector) {
        this(options, defaultIpSelector, null);
    }

    /**
     * @param defaultIpSelector the framework's own accessor, used when the caller named none.
     * @param userAgentOf the request's {@code User-Agent} header, null when absent, which {@link
     *     Options#allowBots} sends with a lookup when it names a crawler.
     * @throws IllegalArgumentException when {@code allowBots} is on and {@code userAgentOf} is null,
     *     or a block condition constrains nothing, holds a {@link Bound} with a NaN limit or writes a
     *     bound as a plain map.
     */
    public Core(Options<R> options, Function<R, String> defaultIpSelector, Function<R, String> userAgentOf) {
        this(options, defaultIpSelector, userAgentOf, System::nanoTime);
    }

    // The clock the logs' minutes count on, for a test to move.
    Core(Options<R> options, Function<R, String> defaultIpSelector, Function<R, String> userAgentOf,
            LongSupplier nanos) {
        this.nanos = nanos;
        Condition.validate(options.blockCondition);
        if (options.allowBots && userAgentOf == null) {
            throw new IllegalArgumentException("internetdata: allowBots sends the request's User-Agent, "
                    + "so the Core needs a userAgentOf that reads it");
        }
        this.options = options;
        this.condition = options.blockCondition;
        this.selector = options.ipSelector != null ? options.ipSelector : defaultIpSelector;
        this.userAgentOf = options.allowBots ? userAgentOf : null;
        this.agents = options.allowBots ? new CrawlerAgents() : null;

        if (options.client != null) {
            this.client = options.client;
        } else {
            InternetData.Builder builder = InternetData.builder()
                    .retries(options.retries)
                    .requestTimeout(options.timeout);
            if (options.apiKey != null) {
                builder.apiKey(options.apiKey);
            }
            if (options.baseUrl != null) {
                builder.baseUrl(options.baseUrl);
            }
            this.client = builder.build();
            if (options.apiKey == null || options.apiKey.isBlank()) {
                warn(NO_KEY);
            }
        }
        // Per call rather than only on the client built above, so an injected client is held to
        // the request path's bound too.
        this.lookupOptions = new LookupOptions().retries(options.retries).requestTimeout(options.timeout);
    }

    /**
     * Whether a {@code User-Agent} names a crawler, the only kind of agent whose verdict can be {@code
     * verified} or {@code spoofed}. It errs toward a match, which costs a lookup.
     */
    public static boolean namesCrawler(String agent) {
        String lower = asciiLowerCase(agent);
        for (String term : Crawlers.TERMS) {
            if (lower.contains(term)) {
                return true;
            }
        }
        return false;
    }

    // A-Z only: a Unicode lowercase would turn the Kelvin sign into a k, and the terms are ASCII.
    private static String asciiLowerCase(String s) {
        char[] chars = s.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            if (chars[i] >= 'A' && chars[i] <= 'Z') {
                chars[i] += 'a' - 'A';
            }
        }
        return new String(chars);
    }

    /** Whether a condition was configured at all. */
    public boolean isBlocking() {
        return condition != null;
    }

    /**
     * Classify one request. Answers null when {@code skip} claimed it.
     *
     * <p>A failed LOOKUP is not thrown: it lands on {@link Lookup#error()} with nothing attached,
     * and the request is let through, or refused under {@code failClosed}. It is logged at most once
     * a minute for this instance: {@code quota_exceeded} (a capped answer, or a key past its quota,
     * a 429 with no answer) and a refused key ({@code unauthorized}, {@code forbidden}) at error
     * level, a {@code network}, {@code server_error} or {@code rate_limited} failure as a warning
     * through {@code onWarn}, each of the three on a minute of its own. A {@code bad_request} is not
     * logged, but for a 404: the API answers no address with one, so the base URL names no lookup API,
     * which is said at error level on the refused key's minute. What CAN throw is a misconfiguration - a condition naming a member the plan does not
     * serve, with {@code onMissingField} set to THROW.
     */
    public Lookup evaluate(R request) {
        if (options.skip != null && options.skip.test(request)) {
            return null;
        }
        String resolved = selector.apply(request);
        String read = resolved == null ? "" : withoutPort(resolved.trim());
        // The client answers a zoned bogon itself, under the text as read.
        boolean bogon = Bogon.isBogon(read);
        String ip = bogon ? read : withoutZone(read);
        if (ip.isEmpty()) {
            warn("could not resolve a client address from this request; pass an ipSelector that "
                    + "knows where yours comes from");
            return new Lookup(options.failClosed, null, null,
                    new InternetDataException(ErrorKind.BAD_REQUEST,
                            "no client address on the request"));
        }
        if (bogon) {
            // Expected in local development. Anywhere else it means a proxy sits in front and its
            // own address is what reached us. The zone stays out of the log: whoever writes the
            // header writes it, and it can be any text.
            warn(NOT_PUBLIC, "resolved the client address as " + withoutZone(ip) + ", which is not a "
                    + "public address. If this application runs behind a proxy or load balancer, "
                    + "configure its trusted-proxy setting or pass an ipSelector that reads your "
                    + "edge's header.");
        }

        String header = agents == null ? null : userAgentOf.apply(request);
        CrawlerAgents.Claim claim = agents == null ? null : agents.claim(ip, header);
        String agent = claim == null ? null : claim.agent();
        // A crawler's agent this lookup goes without: past the address's bound, or cut before the name.
        boolean withheld = claim != null ? agent == null : agents != null && agents.nameCutOff(ip, header);
        LookupOptions perCall = agent != null
                ? new LookupOptions().retries(options.retries).requestTimeout(options.timeout).userAgent(agent)
                : lookupOptions;
        Result result;
        try {
            result = client.lookup(ip, perCall);
        } catch (InternetDataException e) {
            return failed(ip, e, withheld);
        } catch (RuntimeException e) {
            // Whatever else a lookup throws, a transport of the caller's own included, must not reach
            // the request: it fails as one that got no response.
            return failed(ip, new InternetDataException(ErrorKind.NETWORK, "the lookup failed", e), withheld);
        }
        if (condition != null) {
            // A request that sent no agent has no verdict to lack, whatever the plan serves.
            reportMissing(result, agents != null && agent == null);
        }
        if (agent != null && !result.isBogon() && result.userAgent().isEmpty()) {
            report("allowBots sent the request's User-Agent, and the answer carries no user_agent "
                    + "verdict, so no crawler can be let through: it needs a paid plan.");
        }
        // A crawler the answer verifies is never refused, whatever the condition says. Past the
        // address's bound no agent was sent, so only the address's own operator can vouch for it.
        boolean verified = claim != null && (agent == null
                ? result.bot().flatMap(b -> Optional.ofNullable(b.getVerified())).orElse(false)
                : result.userAgent().map(UserAgentVerdict::getVerdict)
                        .map(UserAgentVerdict.VerdictEnum.VERIFIED::equals).orElse(false));
        return new Lookup(condition != null && !verified && Condition.matches(condition, result),
                ip, result, null, withheld);
    }

    private Lookup failed(String ip, InternetDataException error, boolean agentWithheld) {
        logFailure(error);
        return new Lookup(options.failClosed, ip, null, error, agentWithheld);
    }

    // Some proxies write a visitor's address with its port, 45.83.91.1:51234 or [2001:db8::1]:443,
    // which is no address: its lookup failed and the request was let through. A bare IPv6 address has
    // colons of its own and is read whole. A visitor can write any length, so length is checked first.
    private static String withoutPort(String text) {
        if (text.length() > LONGEST_WITH_PORT) {
            return text;
        }
        if (text.startsWith("[")) {
            int close = text.indexOf(']');
            if (close < 0 || (close != text.length() - 1 && !PORT.matcher(text.substring(close + 1)).matches())) {
                return text;
            }
            String inside = text.substring(1, close);
            int colon = inside.indexOf(':');
            if (colon < 0) {
                return text;
            }
            // Spring can bracket any forwarded value containing a colon, including IPv4:port.
            // One colon cannot be IPv6. Only look for a port here if none followed the brackets.
            if (close == text.length() - 1 && colon == inside.lastIndexOf(':')) {
                return withoutIpv4Port(inside);
            }
            return CrawlerAgents.unmapped(inside);
        }
        return withoutIpv4Port(text);
    }

    private static String withoutIpv4Port(String text) {
        int colon = text.indexOf(':');
        boolean ported = colon > 0 && DOTTED_QUAD.matcher(text.substring(0, colon)).matches()
                && PORT.matcher(text.substring(colon)).matches();
        return ported ? text.substring(0, colon) : text;
    }

    // A peer can read off a socket with its zone (RFC 4007), which names an interface on this host and
    // which the API refuses, so a public address is asked about without it.
    private static String withoutZone(String ip) {
        int zone = ip.indexOf('%');
        boolean zoned = zone >= 0 && zone < ip.length() - 1 && ip.lastIndexOf(':', zone) >= 0;
        return zoned ? ip.substring(0, zone) : ip;
    }

    private void reportMissing(Result result, boolean noAgentSent) {
        if (options.onMissingField == Options.OnMissingField.IGNORE) {
            return;
        }
        List<String> missing = new ArrayList<>(Condition.missingMembers(condition, result));
        if (noAgentSent) {
            missing.remove("user_agent");
        }
        if (missing.isEmpty()) {
            return;
        }
        report("blockCondition names " + String.join(", ", missing)
                + ", which your plan does not include, so those terms can never match. An absent "
                + "member means \"not in your plan\", not \"checked, and no\".");
    }

    // A field the answer should carry and does not, handled as onMissingField says.
    private void report(String message) {
        if (options.onMissingField == Options.OnMissingField.IGNORE) {
            return;
        }
        if (options.onMissingField == Options.OnMissingField.THROW) {
            throw new IllegalStateException("internetdata: " + message);
        }
        warn(message);
    }

    // Says what a failed lookup left unchecked. A bad_request is said nowhere, since a visitor can
    // cause one, but for a 404, and only the quota's line holds the error's message.
    private void logFailure(InternetDataException error) {
        String kind = error.kind().name().toLowerCase(Locale.ROOT);
        String outcome = options.failClosed ? "refused" : "let through";
        switch (error.kind()) {
            case QUOTA_EXCEEDED -> logCapped(error);
            case UNAUTHORIZED, FORBIDDEN -> {
                if (due(refusedKeyLoggedAt)) {
                    LOG.log(System.Logger.Level.ERROR, "internetdata: a lookup raised " + kind + ": the API "
                            + "refused this API key, so requests are not being checked. This one was " + outcome
                            + ", with nothing attached. Set a key that works (logged at most once a minute).");
                }
            }
            case NETWORK, SERVER_ERROR, RATE_LIMITED -> {
                if (due(passingLoggedAt)) {
                    emit("internetdata: a lookup raised " + kind + ", so this request was " + outcome
                            + " without being checked (logged at most once a minute).");
                }
            }
            case BAD_REQUEST -> {
                // The API answers no address with a 404, so this base URL is not the lookup API's and
                // nobody is being checked. The URL is not repeated: it can hold a login.
                if (error.statusCode().orElse(0) == 404 && due(refusedKeyLoggedAt)) {
                    LOG.log(System.Logger.Level.ERROR, "internetdata: a lookup raised " + kind + " with a 404, "
                            + "which the API answers no address with, so requests are not being checked. This "
                            + "one was " + outcome + ", with nothing attached. Check the base URL (logged at most "
                            + "once a minute).");
                }
            }
        }
    }

    // Whether this kind of line is due: not within a minute of its last one.
    private boolean due(AtomicReference<Long> loggedAt) {
        long now = nanos.getAsLong();
        Long last = loggedAt.get();
        if (last != null && now - last < FAILURE_LOG_EVERY) {
            return false;
        }
        return loggedAt.compareAndSet(last, now);
    }

    // Loud, since a spent quota leaves every request without its lookup and nothing else says so,
    // and rare, once a minute however many requests fail open.
    private void logCapped(InternetDataException error) {
        if (!due(cappedLoggedAt)) {
            return;
        }
        LOG.log(System.Logger.Level.ERROR, "internetdata: quota_exceeded: " + error.getMessage() + ". "
                + (options.failClosed
                        ? "Requests are refused (failClosed) until an upgrade, a raised overage cap or the quota resets."
                        : "Requests are let through with no lookup attached until an upgrade, a raised overage cap or the quota resets.")
                + " Logged at most once a minute.");
    }

    // A misconfiguration is the same on every request, so saying so once is a warning and saying
    // so a million times is an outage of its own.
    private void warn(String message) {
        warn(message, message);
    }

    // A message holding what a visitor can write, as an address from a header is, is remembered by
    // its kind: by its text it would be logged and kept once for every address they make up.
    private void warn(String kind, String message) {
        if (warned.add(kind)) {
            emit(message);
        }
    }

    private void emit(String message) {
        if (options.onWarn != null) {
            options.onWarn.accept(message);
        } else {
            LOG.log(System.Logger.Level.WARNING, message);
        }
    }
}
