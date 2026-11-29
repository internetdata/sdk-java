package io.internetdata.middleware;

import io.internetdata.Bogon;
import io.internetdata.CappedAnswerException;
import io.internetdata.LookupOptions;
import io.internetdata.Result;
import io.internetdata.InternetData;
import io.internetdata.InternetDataException;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * The framework-agnostic half of a web middleware: resolve a client address, classify it, and
 * decide whether the condition matched.
 *
 * <p>An adapter - the Spring Boot starter - keeps only the parts that are genuinely
 * framework-shaped and shares everything here, so the shared conformance corpus is asserted once
 * for Java rather than once per framework.
 */
public final class Core<R> {
    private static final System.Logger LOG = System.getLogger("io.internetdata");
    // The most often a capped answer is logged: a site that fails open under a spent allowance sees
    // every request fail the same way, and one line a request would be an outage of its own.
    private static final long CAPPED_LOG_EVERY = Duration.ofMinutes(1).toNanos();

    private final Options<R> options;
    private final InternetData client;
    private final LookupOptions lookupOptions;
    private final Function<R, String> selector;
    private final List<Map<String, Object>> condition;
    private final Set<String> warned = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final LongSupplier nanos;
    // When a capped answer was last logged, on nanos; null before the first.
    private final AtomicReference<Long> cappedLoggedAt = new AtomicReference<>();

    /**
     * @param defaultIpSelector the framework's own accessor, used when the caller named none.
     */
    public Core(Options<R> options, Function<R, String> defaultIpSelector) {
        this(options, defaultIpSelector, System::nanoTime);
    }

    // The clock the capped log's minute counts on, for a test to move.
    Core(Options<R> options, Function<R, String> defaultIpSelector, LongSupplier nanos) {
        this.nanos = nanos;
        Condition.validate(options.blockCondition);
        this.options = options;
        this.condition = options.blockCondition;
        this.selector = options.ipSelector != null ? options.ipSelector : defaultIpSelector;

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
        }
        // Per call rather than only on the client built above, so an injected client is held to
        // the request path's bound too.
        this.lookupOptions = new LookupOptions().retries(options.retries).requestTimeout(options.timeout);
    }

    /** Whether a condition was configured at all. */
    public boolean isBlocking() {
        return condition != null;
    }

    /**
     * Classify one request. Answers null when {@code skip} claimed it.
     *
     * <p>A failed LOOKUP is not thrown: it lands on {@link Lookup#error()} and the request is let
     * through. A capped answer is a failed lookup: nothing is attached, {@code failClosed} refuses,
     * and it is logged at error level, naming {@code quota_exceeded}, at most once a minute for this
     * instance. What CAN throw is a misconfiguration - a condition naming a member the plan does
     * not serve, with {@code onMissingField} set to THROW.
     */
    public Lookup evaluate(R request) {
        if (options.skip != null && options.skip.test(request)) {
            return null;
        }
        String resolved = selector.apply(request);
        String ip = resolved == null ? "" : resolved.trim();
        if (ip.isEmpty()) {
            warn("could not resolve a client address from this request; pass an ipSelector that "
                    + "knows where yours comes from");
            return new Lookup(options.failClosed, null, null,
                    new InternetDataException(io.internetdata.ErrorKind.BAD_REQUEST,
                            "no client address on the request"));
        }
        if (Bogon.isBogon(ip)) {
            // Expected in local development. Anywhere else it means a proxy sits in front and its
            // own address is what reached us.
            warn("resolved the client address as " + ip + ", which is not a public address. If "
                    + "this application runs behind a proxy or load balancer, configure its "
                    + "trusted-proxy setting or pass an ipSelector that reads your edge's header.");
        }

        Result result;
        try {
            result = client.lookup(ip, lookupOptions);
        } catch (InternetDataException e) {
            if (e instanceof CappedAnswerException) {
                logCapped(e);
            }
            return new Lookup(options.failClosed, ip, null, e);
        }
        if (condition != null) {
            reportMissing(result);
        }
        return new Lookup(
                condition != null && Condition.matches(condition, result), ip, result, null);
    }

    private void reportMissing(Result result) {
        if (options.onMissingField == Options.OnMissingField.IGNORE) {
            return;
        }
        List<String> missing = Condition.missingMembers(condition, result);
        if (missing.isEmpty()) {
            return;
        }
        String message = "blockCondition names " + String.join(", ", missing)
                + ", which your plan does not include, so those terms can never match. An absent "
                + "member means \"not in your plan\", not \"checked, and no\".";
        if (options.onMissingField == Options.OnMissingField.THROW) {
            throw new IllegalStateException("internetdata: " + message);
        }
        warn(message);
    }

    // Loud, since a spent allowance leaves every request without its lookup and nothing else says so,
    // and rare, once a minute however many requests fail open.
    private void logCapped(InternetDataException error) {
        long now = nanos.getAsLong();
        Long last = cappedLoggedAt.get();
        if (last != null && now - last < CAPPED_LOG_EVERY) {
            return;
        }
        if (!cappedLoggedAt.compareAndSet(last, now)) {
            return;
        }
        LOG.log(System.Logger.Level.ERROR, "internetdata: quota_exceeded: " + error.getMessage() + ". "
                + (options.failClosed
                        ? "Requests are refused (failClosed) until an upgrade, a raised cap or the next allowance window."
                        : "Requests are let through with no lookup attached until an upgrade, a raised cap or the next allowance window.")
                + " Logged at most once a minute.");
    }

    // A misconfiguration is the same on every request, so saying so once is a warning and saying
    // so a million times is an outage of its own.
    private void warn(String message) {
        if (!warned.add(message)) {
            return;
        }
        if (options.onWarn != null) {
            options.onWarn.accept(message);
        } else {
            LOG.log(System.Logger.Level.WARNING, message);
        }
    }
}
